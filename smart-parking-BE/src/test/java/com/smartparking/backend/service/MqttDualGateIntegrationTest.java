package com.smartparking.backend.service;

import com.smartparking.backend.controller.BarrierController;
import com.smartparking.backend.entity.ParkingSession;
import com.smartparking.backend.entity.ParkingSpot;
import com.smartparking.backend.entity.Payment;
import com.smartparking.backend.entity.Reservation;
import com.smartparking.backend.entity.SimulationClock;
import com.smartparking.backend.entity.User;
import com.smartparking.backend.enums.ClockType;
import com.smartparking.backend.enums.ParkingSessionStatus;
import com.smartparking.backend.enums.ParkingSessionType;
import com.smartparking.backend.enums.ParkingSpotStatus;
import com.smartparking.backend.enums.PaymentMethod;
import com.smartparking.backend.enums.PaymentStatus;
import com.smartparking.backend.enums.UserRole;
import com.smartparking.backend.enums.UserStatus;
import com.smartparking.backend.repository.OvernightRequestRepository;
import com.smartparking.backend.repository.ParkingSessionRepository;
import com.smartparking.backend.repository.ParkingSpotRepository;
import com.smartparking.backend.repository.PaymentRepository;
import com.smartparking.backend.repository.ReservationRepository;
import com.smartparking.backend.repository.UserRepository;
import com.smartparking.backend.request.ParkingSessionCheckInRequest;
import com.smartparking.backend.request.ReservationRequest;
import com.smartparking.backend.response.BarrierStatusResponse;
import com.smartparking.backend.response.ParkingSessionResponse;
import com.smartparking.backend.response.ReservationResponse;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MqttDualGateIntegrationTest {

    private static final String BROKER_URL = "tcp://127.0.0.1:1883";
    private static final String TOPIC_SLOTS_STATUS = "parking/slots/status";
    private static final String TOPIC_GATE_STATUS = "parking/gate/status";
    private static final String TOPIC_SLOTS_RESERVE = "parking/slots/reserve";
    private static final String TOPIC_GATE_CMD = "parking/gate/cmd";
    private static final String TOPIC_GATE_OLED = "parking/gate/oled";

    private record CapturedMsg(String topic, String payload, long receivedAtMs) {
    }

    private ParkingSpotRepository spotRepository;
    private ReservationRepository reservationRepository;
    private ParkingSessionRepository sessionRepository;
    private UserRepository userRepository;
    private PaymentRepository paymentRepository;
    private OvernightRequestRepository overnightRequestRepository;
    private SimulationClockService clockService;
    private TransactionTemplate transactionTemplate;

    private MqttHardwareBridgeService bridge;
    private BarrierController barrierController;
    private ParkingSessionService parkingSessionService;
    private PaymentService paymentService;
    private ReservationService reservationService;
    private ParkingSpotService parkingSpotService;

    private MqttClient gatewayMqtt;
    private final BlockingQueue<CapturedMsg> reserveMsgs = new LinkedBlockingQueue<>();
    private final BlockingQueue<CapturedMsg> gateCmdMsgs = new LinkedBlockingQueue<>();
    private final BlockingQueue<CapturedMsg> oledMsgs = new LinkedBlockingQueue<>();

    private final Map<Long, ParkingSpot> spotsById = new LinkedHashMap<>();
    private final Map<String, User> usersByCode = new LinkedHashMap<>();
    private final Map<String, Reservation> reservationsByCode = new LinkedHashMap<>();
    private final Map<String, ParkingSession> sessionsByCode = new LinkedHashMap<>();
    private final Map<String, Payment> paymentsByCode = new LinkedHashMap<>();
    private final AtomicLong seqGen = new AtomicLong(100);
    private final AtomicReference<ParkingSessionService> sessionServiceRef = new AtomicReference<>();

    private LocalDateTime inClockTime;
    private LocalDateTime outClockTime;
    private String testTopicPrefix;

    @BeforeEach
    void setUp() throws Exception {
        testTopicPrefix = "test/" + UUID.randomUUID().toString().substring(0, 8) + "/";
        spotsById.clear();
        usersByCode.clear();
        reservationsByCode.clear();
        sessionsByCode.clear();
        paymentsByCode.clear();
        reserveMsgs.clear();
        gateCmdMsgs.clear();
        oledMsgs.clear();

        inClockTime = LocalDateTime.of(2026, 11, 29, 10, 0, 0);
        outClockTime = LocalDateTime.of(2026, 11, 29, 12, 0, 0);

        initSpots();
        initUsers();
        initMocks();

        bridge = createBridge("SpringBoot_Test_BE_" + UUID.randomUUID().toString().substring(0, 8));
        barrierController = new BarrierController(bridge);
        paymentService = new PaymentService(
                overnightRequestRepository,
                paymentRepository,
                sessionRepository,
                spotRepository,
                reservationRepository,
                bridge
        );
        parkingSessionService = new ParkingSessionService(
                sessionRepository,
                spotRepository,
                reservationRepository,
                userRepository,
                clockService,
                paymentService,
                bridge
        );
        ReflectionTestUtils.setField(parkingSessionService, "expectedInQrPayload", "SMARTPARKING:IN:GATE01");
        sessionServiceRef.set(parkingSessionService);
        reservationService = new ReservationService(reservationRepository, spotRepository, userRepository, bridge);
        parkingSpotService = new ParkingSpotService(spotRepository, reservationRepository, sessionRepository, bridge);

        connectTestGateway();
        Thread.sleep(200);

        bridge.start();
        awaitTrue(bridge::isConnected, 5000, "Backend MQTT client failed to connect to Mosquitto");
        drainInitialSync();
    }

    @AfterEach
    void tearDown() {
        if (bridge != null) {
            bridge.stop();
        }
        if (gatewayMqtt != null) {
            try {
                if (gatewayMqtt.isConnected()) {
                    gatewayMqtt.disconnect();
                }
                gatewayMqtt.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void initSpots() throws Exception {
        spotsById.put(1L, createSpot(1L, "B1", "A01", ParkingSpotStatus.AVAILABLE));
        spotsById.put(2L, createSpot(2L, "B1", "A02", ParkingSpotStatus.AVAILABLE));
        spotsById.put(3L, createSpot(3L, "B2", "A01", ParkingSpotStatus.AVAILABLE));
        spotsById.put(4L, createSpot(4L, "B2", "A02", ParkingSpotStatus.AVAILABLE));
    }

    private void initUsers() throws Exception {
        usersByCode.put("A", createUser(1L, "A", "User A", "29A-111.11"));
        usersByCode.put("B", createUser(2L, "B", "User B", "29A-222.22"));
    }

    @SuppressWarnings("unchecked")
    private void initMocks() {
        spotRepository = mock(ParkingSpotRepository.class);
        reservationRepository = mock(ReservationRepository.class);
        sessionRepository = mock(ParkingSessionRepository.class);
        userRepository = mock(UserRepository.class);
        paymentRepository = mock(PaymentRepository.class);
        overnightRequestRepository = mock(OvernightRequestRepository.class);
        clockService = mock(SimulationClockService.class);
        transactionTemplate = mock(TransactionTemplate.class);

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(null);
        });

        when(spotRepository.findAll()).thenAnswer(inv -> new ArrayList<>(spotsById.values()));
        when(spotRepository.findAllByOrderByFloorCodeAscSpotCodeAsc()).thenAnswer(inv ->
                spotsById.values().stream()
                        .sorted(Comparator.comparing(ParkingSpot::getFloorCode).thenComparing(ParkingSpot::getSpotCode))
                        .toList()
        );
        when(spotRepository.findByStatusOrderByFloorCodeAscSpotCodeAsc(any(ParkingSpotStatus.class))).thenAnswer(inv -> {
            ParkingSpotStatus status = inv.getArgument(0);
            return spotsById.values().stream()
                    .filter(s -> s.getStatus() == status)
                    .sorted(Comparator.comparing(ParkingSpot::getFloorCode).thenComparing(ParkingSpot::getSpotCode))
                    .toList();
        });
        when(spotRepository.findByIdForUpdate(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(spotsById.get(inv.getArgument(0)))
        );
        when(spotRepository.findByFloorCodeAndSpotCode(anyString(), anyString())).thenAnswer(inv -> {
            String floor = inv.getArgument(0);
            String code = inv.getArgument(1);
            return spotsById.values().stream()
                    .filter(s -> s.getFloorCode().equalsIgnoreCase(floor) && s.getSpotCode().equalsIgnoreCase(code))
                    .findFirst();
        });
        when(spotRepository.save(any(ParkingSpot.class))).thenAnswer(inv -> inv.getArgument(0));
        when(spotRepository.saveAndFlush(any(ParkingSpot.class))).thenAnswer(inv -> inv.getArgument(0));

        when(userRepository.findByUserCode(anyString())).thenAnswer(inv ->
                Optional.ofNullable(usersByCode.get(((String) inv.getArgument(0)).toUpperCase()))
        );

        when(reservationRepository.save(any(Reservation.class))).thenAnswer(inv -> {
            Reservation r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", seqGen.incrementAndGet());
            }
            if (r.getCreatedAt() == null) {
                ReflectionTestUtils.setField(r, "createdAt", LocalDateTime.now());
            }
            reservationsByCode.put(r.getReservationCode(), r);
            return r;
        });
        when(reservationRepository.saveAndFlush(any(Reservation.class))).thenAnswer(inv -> {
            Reservation r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", seqGen.incrementAndGet());
            }
            if (r.getCreatedAt() == null) {
                ReflectionTestUtils.setField(r, "createdAt", LocalDateTime.now());
            }
            reservationsByCode.put(r.getReservationCode(), r);
            return r;
        });
        when(reservationRepository.findByReservationCode(anyString())).thenAnswer(inv ->
                Optional.ofNullable(reservationsByCode.get(inv.getArgument(0)))
        );
        when(reservationRepository.findByReservationCodeForUpdate(anyString())).thenAnswer(inv ->
                Optional.ofNullable(reservationsByCode.get(inv.getArgument(0)))
        );
        when(reservationRepository.countActiveReservationsForSpot(anyLong())).thenAnswer(inv -> {
            Long spotId = inv.getArgument(0);
            return reservationsByCode.values().stream()
                    .filter(r -> r.getSpot().getId().equals(spotId))
                    .filter(r -> List.of("PENDING", "CONFIRMED", "CHECKED_IN").contains(r.getStatus()))
                    .count();
        });
        when(reservationRepository.existsBySpot_IdAndStatusIn(anyLong(), anyCollection())).thenAnswer(inv -> {
            Long spotId = inv.getArgument(0);
            Collection<String> statuses = inv.getArgument(1);
            return reservationsByCode.values().stream()
                    .anyMatch(r -> r.getSpot().getId().equals(spotId) && statuses.contains(r.getStatus()));
        });
        when(reservationRepository.findCheckInCandidatesForUpdate(anyLong(), anyString())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            String plate = inv.getArgument(1);
            return reservationsByCode.values().stream()
                    .filter(r -> r.getUser().getId().equals(userId))
                    .filter(r -> r.getLicensePlate().replaceAll("\\s+", "").equalsIgnoreCase(plate))
                    .filter(r -> List.of("PENDING", "CONFIRMED").contains(r.getStatus()))
                    .sorted(Comparator.comparing(Reservation::getStartTime))
                    .toList();
        });

        when(sessionRepository.save(any(ParkingSession.class))).thenAnswer(inv -> {
            ParkingSession s = inv.getArgument(0);
            if (s.getId() == null) {
                ReflectionTestUtils.setField(s, "id", seqGen.incrementAndGet());
            }
            if (s.getCreatedAt() == null) {
                LocalDateTime now = LocalDateTime.now();
                ReflectionTestUtils.setField(s, "createdAt", now);
                ReflectionTestUtils.setField(s, "updatedAt", now);
            }
            sessionsByCode.put(s.getSessionCode(), s);
            return s;
        });
        when(sessionRepository.saveAndFlush(any(ParkingSession.class))).thenAnswer(inv -> {
            ParkingSession s = inv.getArgument(0);
            if (s.getId() == null) {
                ReflectionTestUtils.setField(s, "id", seqGen.incrementAndGet());
            }
            if (s.getCreatedAt() == null) {
                LocalDateTime now = LocalDateTime.now();
                ReflectionTestUtils.setField(s, "createdAt", now);
                ReflectionTestUtils.setField(s, "updatedAt", now);
            }
            sessionsByCode.put(s.getSessionCode(), s);
            return s;
        });
        when(sessionRepository.findBySessionCodeForUpdate(anyString())).thenAnswer(inv ->
                Optional.ofNullable(sessionsByCode.get(inv.getArgument(0)))
        );
        when(sessionRepository.existsByUser_IdAndStatusIn(anyLong(), anyCollection())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Collection<ParkingSessionStatus> statuses = inv.getArgument(1);
            return sessionsByCode.values().stream()
                    .anyMatch(s -> s.getUser() != null && s.getUser().getId().equals(userId) && statuses.contains(s.getStatus()));
        });
        when(sessionRepository.existsByLicensePlateAndStatusIn(anyString(), anyCollection())).thenAnswer(inv -> {
            String plate = inv.getArgument(0);
            Collection<ParkingSessionStatus> statuses = inv.getArgument(1);
            return sessionsByCode.values().stream()
                    .anyMatch(s -> s.getLicensePlate().equalsIgnoreCase(plate) && statuses.contains(s.getStatus()));
        });
        when(sessionRepository.existsBySpot_IdAndStatusIn(anyLong(), anyCollection())).thenAnswer(inv -> {
            Long spotId = inv.getArgument(0);
            Collection<ParkingSessionStatus> statuses = inv.getArgument(1);
            return sessionsByCode.values().stream()
                    .anyMatch(s -> s.getSpot().getId().equals(spotId) && statuses.contains(s.getStatus()));
        });
        when(sessionRepository.findFirstBySpot_IdAndStatusOrderByCheckInTimeDesc(anyLong(), any(ParkingSessionStatus.class)))
                .thenAnswer(inv -> {
                    Long spotId = inv.getArgument(0);
                    ParkingSessionStatus status = inv.getArgument(1);
                    return sessionsByCode.values().stream()
                            .filter(s -> s.getSpot().getId().equals(spotId) && s.getStatus() == status)
                            .max(Comparator.comparing(ParkingSession::getCheckInTime));
                });
        when(sessionRepository.existsByReservation_Id(anyLong())).thenAnswer(inv -> {
            Long resId = inv.getArgument(0);
            return sessionsByCode.values().stream()
                    .anyMatch(s -> s.getReservation() != null && s.getReservation().getId().equals(resId));
        });

        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> {
            Payment p = inv.getArgument(0);
            if (p.getId() == null) {
                ReflectionTestUtils.setField(p, "id", seqGen.incrementAndGet());
            }
            paymentsByCode.put(p.getPaymentCode(), p);
            return p;
        });
        when(paymentRepository.saveAndFlush(any(Payment.class))).thenAnswer(inv -> {
            Payment p = inv.getArgument(0);
            if (p.getId() == null) {
                ReflectionTestUtils.setField(p, "id", seqGen.incrementAndGet());
            }
            paymentsByCode.put(p.getPaymentCode(), p);
            return p;
        });
        when(paymentRepository.findByParkingSession_Id(anyLong())).thenAnswer(inv -> {
            Long sessionId = inv.getArgument(0);
            return paymentsByCode.values().stream()
                    .filter(p -> p.getParkingSession().getId().equals(sessionId))
                    .findFirst();
        });
        when(paymentRepository.findByPaymentCodeForUpdate(anyString())).thenAnswer(inv ->
                Optional.ofNullable(paymentsByCode.get(inv.getArgument(0)))
        );

        when(overnightRequestRepository.existsApprovedForSessionAndNight(anyLong(), any())).thenReturn(false);

        when(clockService.getByType(ClockType.IN)).thenAnswer(inv -> createClock(ClockType.IN, inClockTime));
        when(clockService.getByType(ClockType.OUT)).thenAnswer(inv -> createClock(ClockType.OUT, outClockTime));
    }

    @SuppressWarnings("unchecked")
    private MqttHardwareBridgeService createBridge(String clientId) {
        ObjectProvider<ParkingSessionService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenAnswer(inv -> sessionServiceRef.get());
        MqttHardwareBridgeService svc = new MqttHardwareBridgeService(
                spotRepository,
                reservationRepository,
                sessionRepository,
                provider,
                transactionTemplate
        );
        ReflectionTestUtils.setField(svc, "mqttEnabled", true);
        ReflectionTestUtils.setField(svc, "brokerUrl", BROKER_URL);
        ReflectionTestUtils.setField(svc, "clientId", clientId);
        ReflectionTestUtils.setField(svc, "topicPrefix", testTopicPrefix);
        return svc;
    }

    private void connectTestGateway() throws Exception {
        gatewayMqtt = new MqttClient(
                BROKER_URL,
                "ESP32_Test_GW_" + UUID.randomUUID().toString().substring(0, 8),
                new MemoryPersistence()
        );
        gatewayMqtt.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
            }

            @Override
            public void connectionLost(Throwable cause) {
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                CapturedMsg captured = new CapturedMsg(topic, payload, System.currentTimeMillis());
                if ((testTopicPrefix + TOPIC_SLOTS_RESERVE).equals(topic)) {
                    reserveMsgs.offer(captured);
                } else if ((testTopicPrefix + TOPIC_GATE_CMD).equals(topic)) {
                    gateCmdMsgs.offer(captured);
                } else if ((testTopicPrefix + TOPIC_GATE_OLED).equals(topic)) {
                    oledMsgs.offer(captured);
                }
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
            }
        });

        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setCleanSession(true);
        opts.setConnectionTimeout(5);
        gatewayMqtt.connect(opts);
        gatewayMqtt.subscribe(
                new String[]{
                        testTopicPrefix + TOPIC_SLOTS_RESERVE,
                        testTopicPrefix + TOPIC_GATE_CMD,
                        testTopicPrefix + TOPIC_GATE_OLED
                },
                new int[]{1, 1, 1}
        );
    }

    private void drainInitialSync() throws Exception {
        for (int i = 0; i < 4; i++) {
            assertNotNull(reserveMsgs.poll(3, TimeUnit.SECONDS), "Expected initial sync reserve message #" + i);
        }
        assertNotNull(oledMsgs.poll(3, TimeUnit.SECONDS), "Expected initial sync OLED message");
        Thread.sleep(100);
        reserveMsgs.clear();
        gateCmdMsgs.clear();
        oledMsgs.clear();
    }

    private void publishFromGateway(String topic, String json) throws Exception {
        MqttMessage msg = new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
        msg.setQos(1);
        gatewayMqtt.publish(testTopicPrefix + topic, msg);
    }

    private CapturedMsg awaitMsg(BlockingQueue<CapturedMsg> queue, long timeoutMs, String desc) throws Exception {
        CapturedMsg msg = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        assertNotNull(msg, "Timed out waiting for MQTT message: " + desc);
        return msg;
    }

    private void awaitTrue(BooleanSupplier condition, long timeoutMs, String message) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    private ParkingSpot createSpot(Long id, String floor, String code, ParkingSpotStatus status) throws Exception {
        Constructor<ParkingSpot> ctor = ParkingSpot.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        ParkingSpot spot = ctor.newInstance();
        ReflectionTestUtils.setField(spot, "id", id);
        ReflectionTestUtils.setField(spot, "floorCode", floor);
        ReflectionTestUtils.setField(spot, "spotCode", code);
        ReflectionTestUtils.setField(spot, "status", status);
        return spot;
    }

    private User createUser(Long id, String userCode, String fullName, String plate) throws Exception {
        Constructor<User> ctor = User.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        User user = ctor.newInstance();
        ReflectionTestUtils.setField(user, "id", id);
        ReflectionTestUtils.setField(user, "userCode", userCode);
        ReflectionTestUtils.setField(user, "fullName", fullName);
        ReflectionTestUtils.setField(user, "licensePlate", plate);
        ReflectionTestUtils.setField(user, "role", UserRole.USER);
        ReflectionTestUtils.setField(user, "status", UserStatus.ACTIVE);
        ReflectionTestUtils.setField(user, "createdAt", LocalDateTime.now());
        return user;
    }

    private SimulationClock createClock(ClockType type, LocalDateTime time) throws Exception {
        Constructor<SimulationClock> ctor = SimulationClock.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        SimulationClock clock = ctor.newInstance();
        ReflectionTestUtils.setField(clock, "clockType", type);
        ReflectionTestUtils.setField(clock, "initialTime", time);
        ReflectionTestUtils.setField(clock, "simulatedTime", time);
        ReflectionTestUtils.setField(clock, "running", false);
        ReflectionTestUtils.setField(clock, "speedMultiplier", BigDecimal.ONE);
        return clock;
    }

    @Test
    void case1_walkInQrCheckIn_opensInGate_andBlinksGuidingLed() throws Exception {
        ParkingSessionResponse session = parkingSessionService.checkIn(
                new ParkingSessionCheckInRequest("SMARTPARKING:IN:GATE01", null, null, "A", null, "0901", "29A-111.11", false)
        );
        assertEquals(ParkingSessionType.WALK_IN, session.sessionType());
        assertEquals("B1", session.floorCode());
        assertEquals("A01", session.spotCode());

        CapturedMsg reserve = awaitMsg(reserveMsgs, 3000, "guiding blink LED");
        CapturedMsg gateCmd = awaitMsg(gateCmdMsgs, 3000, "IN gate OPEN");
        CapturedMsg oled = awaitMsg(oledMsgs, 3000, "OLED after walk-in check-in");

        assertEquals("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":2}", reserve.payload());
        assertEquals("{\"gate\":\"IN\",\"action\":\"OPEN\"}", gateCmd.payload());
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S2 | F2:S1,S2\"}", oled.payload());

        BarrierStatusResponse status = barrierController.getStatus();
        assertEquals("OPEN", status.inGateState());
        assertEquals("CLOSED", status.outGateState());
        assertTrue(status.mqttConnected());
        System.out.println("[CASE 1 PASS] Walk-in QR -> LED=" + reserve.payload() + " | GATE=" + gateCmd.payload() + " | OLED=" + oled.payload());
    }

    @Test
    void case2_reservationCreateThenCheckIn_transitionsLedFromSolidToGuidingBlink() throws Exception {
        ReservationResponse reservation = reservationService.create(
                new ReservationRequest("B", 2L, inClockTime.plusMinutes(10), null, "0902", false)
        );
        assertNotNull(reservation.reservationCode());

        CapturedMsg bookedLed = awaitMsg(reserveMsgs, 3000, "reserved solid LED");
        CapturedMsg bookedOled = awaitMsg(oledMsgs, 3000, "OLED after booking");
        assertEquals("{\"node_id\":1,\"slot_index\":1,\"is_reserved\":1}", bookedLed.payload());
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S1 | F2:S1,S2\"}", bookedOled.payload());

        ParkingSessionResponse session = parkingSessionService.checkIn(
                new ParkingSessionCheckInRequest("SMARTPARKING:IN:GATE01", null, null, "B", null, null, "29A-222.22", false)
        );
        assertEquals(ParkingSessionType.RESERVATION, session.sessionType());

        CapturedMsg guidingLed = awaitMsg(reserveMsgs, 3000, "guiding blink LED");
        CapturedMsg gateCmd = awaitMsg(gateCmdMsgs, 3000, "IN gate OPEN");
        CapturedMsg checkInOled = awaitMsg(oledMsgs, 3000, "OLED after reservation check-in");
        assertEquals("{\"node_id\":1,\"slot_index\":1,\"is_reserved\":2}", guidingLed.payload());
        assertEquals("{\"gate\":\"IN\",\"action\":\"OPEN\"}", gateCmd.payload());
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S1 | F2:S1,S2\"}", checkInOled.payload());
        System.out.println("[CASE 2 PASS] Reservation Book=" + bookedLed.payload() + " -> CheckIn=" + guidingLed.payload() + " | GATE=" + gateCmd.payload());
    }

    @Test
    void case3_slotSensorEvents_andHeartbeatProtection() throws Exception {
        spotsById.get(1L).reserve();
        spotsById.get(2L).reserve();

        publishFromGateway(TOPIC_SLOTS_STATUS, "{\"node_id\":1,\"slot_code\":\"F1_S1\",\"is_occupied\":1}");
        awaitTrue(() -> spotsById.get(1L).getStatus() == ParkingSpotStatus.OCCUPIED, 3000, "B1:A01 should become OCCUPIED");
        CapturedMsg oledOccupied = awaitMsg(oledMsgs, 3000, "OLED after sensor occupy");
        assertEquals("{\"free_slots\":2,\"text\":\"F1:- | F2:S1,S2\"}", oledOccupied.payload());

        publishFromGateway(TOPIC_SLOTS_STATUS, "{\"node_id\":1,\"slot_code\":\"F1_S2\",\"is_occupied\":0}");
        Thread.sleep(300);
        assertEquals(ParkingSpotStatus.RESERVED, spotsById.get(2L).getStatus());
        assertNull(reserveMsgs.poll(200, TimeUnit.MILLISECONDS));

        publishFromGateway(TOPIC_SLOTS_STATUS, "{\"node_id\":1,\"slot_code\":\"F1_S1\",\"is_occupied\":0}");
        awaitTrue(() -> spotsById.get(1L).getStatus() == ParkingSpotStatus.AVAILABLE, 3000, "B1:A01 should become AVAILABLE");
        CapturedMsg ledOff = awaitMsg(reserveMsgs, 3000, "LED OFF after car left");
        CapturedMsg oledFreed = awaitMsg(oledMsgs, 3000, "OLED after car left");
        assertEquals("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":0}", ledOff.payload());
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S1 | F2:S1,S2\"}", oledFreed.payload());

        spotsById.get(1L).occupy();
        Reservation activeRes = new Reservation("RSV-HOLD-1", "User A", "0901", "29A-111.11", spotsById.get(1L), usersByCode.get("A"), inClockTime, null, false);
        reservationsByCode.put(activeRes.getReservationCode(), activeRes);
        publishFromGateway(TOPIC_SLOTS_STATUS, "{\"node_id\":1,\"slot_code\":\"F1_S1\",\"is_occupied\":0}");
        awaitTrue(() -> spotsById.get(1L).getStatus() == ParkingSpotStatus.RESERVED, 3000, "B1:A01 should return to RESERVED");
        CapturedMsg ledReserved = awaitMsg(reserveMsgs, 3000, "LED SOLID when another reservation exists");
        assertEquals("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":1}", ledReserved.payload());
        System.out.println("[CASE 3 PASS] Sensor occupy/leave + heartbeat protection + next-reservation solid LED verified.");
    }

    @Test
    void case4_dualGateStatusUplink_andLegacyFallback() throws Exception {
        publishFromGateway(TOPIC_GATE_STATUS, "{\"car_at_gate\":1,\"in_state\":\"OPEN\",\"out_state\":\"CLOSED\"}");
        awaitTrue(() -> barrierController.getStatus().carAtGate() && "OPEN".equals(barrierController.getStatus().inGateState()), 3000, "Should update carAtGate=true and inGateState=OPEN");
        assertEquals("CLOSED", barrierController.getStatus().outGateState());

        publishFromGateway(TOPIC_GATE_STATUS, "{\"car_at_gate\":0,\"in_state\":\"CLOSED\",\"out_state\":\"CLOSED\"}");
        awaitTrue(() -> !barrierController.getStatus().carAtGate() && "CLOSED".equals(barrierController.getStatus().inGateState()), 3000, "Should update carAtGate=false and inGateState=CLOSED");

        publishFromGateway(TOPIC_GATE_STATUS, "{\"car_at_gate\":0,\"in_state\":\"CLOSED\",\"out_state\":\"OPEN\"}");
        awaitTrue(() -> "OPEN".equals(barrierController.getStatus().outGateState()), 3000, "Should update outGateState=OPEN");
        assertEquals("CLOSED", barrierController.getStatus().inGateState());

        publishFromGateway(TOPIC_GATE_STATUS, "{\"car_at_gate\":1,\"gate_state\":\"OPEN\"}");
        awaitTrue(() -> barrierController.getStatus().carAtGate() && "OPEN".equals(barrierController.getStatus().inGateState()), 3000, "Legacy gate_state fallback should update inGateState");
        System.out.println("[CASE 4 PASS] Dual gate uplink (in_state/out_state/car_at_gate) & legacy fallback verified.");
    }

    @Test
    void case5_checkOutAndPaymentConfirm_opensOutGateAndAutoClosesAfter5Seconds() throws Exception {
        ParkingSpot spot = spotsById.get(1L);
        spot.occupy();
        ParkingSession session = new ParkingSession(
                "SES-TEST-01",
                ParkingSessionType.WALK_IN,
                "User A",
                "0901",
                "29A-111.11",
                spot,
                usersByCode.get("A"),
                null,
                inClockTime,
                false
        );
        ReflectionTestUtils.setField(session, "id", 101L);
        sessionsByCode.put(session.getSessionCode(), session);

        parkingSessionService.checkOut("SES-TEST-01");
        assertEquals(ParkingSpotStatus.AVAILABLE, spot.getStatus());
        CapturedMsg ledOff = awaitMsg(reserveMsgs, 3000, "LED OFF on checkout");
        CapturedMsg oledAfterOut = awaitMsg(oledMsgs, 3000, "OLED on checkout");
        assertEquals("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":0}", ledOff.payload());
        assertEquals("{\"free_slots\":4,\"text\":\"F1:S1,S2 | F2:S1,S2\"}", oledAfterOut.payload());
        assertNull(gateCmdMsgs.poll(250, TimeUnit.MILLISECONDS), "Check-out must NOT open barrier before payment");

        Payment pendingPayment = paymentsByCode.values().iterator().next();
        assertEquals(PaymentStatus.PENDING, pendingPayment.getStatus());

        long openCalledAt = System.currentTimeMillis();
        Payment confirmed = paymentService.confirmPayment(pendingPayment.getPaymentCode());
        assertEquals(PaymentStatus.SUCCESS, confirmed.getStatus());

        CapturedMsg outOpen = awaitMsg(gateCmdMsgs, 3000, "OUT gate OPEN after payment");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"OPEN\"}", outOpen.payload());
        assertEquals("OPEN", barrierController.getStatus().outGateState());
        assertEquals("CLOSED", barrierController.getStatus().inGateState());

        CapturedMsg outClose = awaitMsg(gateCmdMsgs, 7000, "OUT gate auto-CLOSE after 5s");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"CLOSE\"}", outClose.payload());
        long elapsedMs = outClose.receivedAtMs() - openCalledAt;
        assertTrue(elapsedMs >= 4500 && elapsedMs <= 6500, "Expected ~5000ms auto-close, actual=" + elapsedMs + "ms");
        assertEquals("CLOSED", barrierController.getStatus().outGateState());
        System.out.println("[CASE 5 PASS] Payment confirmed -> OUT OPEN -> Auto OUT CLOSE in " + elapsedMs + " ms.");
    }

    @Test
    void case6_manualBarrierControl_andOutAutoCloseOverride() throws Exception {
        barrierController.open("IN");
        assertEquals("{\"gate\":\"IN\",\"action\":\"OPEN\"}", awaitMsg(gateCmdMsgs, 3000, "Manual IN OPEN").payload());
        assertEquals("OPEN", barrierController.getStatus().inGateState());
        assertEquals("CLOSED", barrierController.getStatus().outGateState());

        barrierController.close("IN");
        assertEquals("{\"gate\":\"IN\",\"action\":\"CLOSE\"}", awaitMsg(gateCmdMsgs, 3000, "Manual IN CLOSE").payload());
        assertEquals("CLOSED", barrierController.getStatus().inGateState());

        barrierController.open("OUT");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"OPEN\"}", awaitMsg(gateCmdMsgs, 3000, "Manual OUT OPEN").payload());
        assertEquals("OPEN", barrierController.getStatus().outGateState());
        assertEquals("CLOSED", barrierController.getStatus().inGateState());

        barrierController.close("OUT");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"CLOSE\"}", awaitMsg(gateCmdMsgs, 3000, "Manual OUT CLOSE").payload());
        assertEquals("CLOSED", barrierController.getStatus().outGateState());

        // Timer override test: auto-close at 1500ms should be cancelled by manual OUT OPEN
        bridge.openOutGateTemporarily(1500L);
        assertEquals("{\"gate\":\"OUT\",\"action\":\"OPEN\"}", awaitMsg(gateCmdMsgs, 3000, "Temp OUT OPEN").payload());
        Thread.sleep(300);
        barrierController.open("OUT");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"OPEN\"}", awaitMsg(gateCmdMsgs, 3000, "Manual OUT OPEN override").payload());
        assertNull(gateCmdMsgs.poll(1800, TimeUnit.MILLISECONDS), "Cancelled timer must NOT close OUT gate");
        assertEquals("OPEN", barrierController.getStatus().outGateState());

        barrierController.close("OUT");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"CLOSE\"}", awaitMsg(gateCmdMsgs, 3000, "Manual OUT CLOSE after override").payload());
        System.out.println("[CASE 6 PASS] Manual IN/OUT control and OUT timer override verified.");
    }

    @Test
    void case7_maintenanceAndReservationCancelReject_ledAndOledSync() throws Exception {
        parkingSpotService.startMaintenance(3L);
        assertEquals("{\"node_id\":2,\"slot_index\":0,\"is_reserved\":1}", awaitMsg(reserveMsgs, 3000, "Maint LED ON").payload());
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S1,S2 | F2:S2\"}", awaitMsg(oledMsgs, 3000, "OLED maint").payload());

        parkingSpotService.endMaintenance(3L);
        assertEquals("{\"node_id\":2,\"slot_index\":0,\"is_reserved\":0}", awaitMsg(reserveMsgs, 3000, "Maint LED OFF").payload());
        assertEquals("{\"free_slots\":4,\"text\":\"F1:S1,S2 | F2:S1,S2\"}", awaitMsg(oledMsgs, 3000, "OLED end maint").payload());

        ReservationResponse r1 = reservationService.create(
                new ReservationRequest("A", 4L, LocalDateTime.now().plusHours(2), null, "0901", false)
        );
        assertEquals("{\"node_id\":2,\"slot_index\":1,\"is_reserved\":1}", awaitMsg(reserveMsgs, 3000, "Book r1 LED").payload());
        awaitMsg(oledMsgs, 3000, "Book r1 OLED");

        reservationService.reject(r1.reservationCode());
        assertEquals("{\"node_id\":2,\"slot_index\":1,\"is_reserved\":0}", awaitMsg(reserveMsgs, 3000, "Reject r1 LED OFF").payload());
        assertEquals("{\"free_slots\":4,\"text\":\"F1:S1,S2 | F2:S1,S2\"}", awaitMsg(oledMsgs, 3000, "Reject r1 OLED").payload());

        ReservationResponse r2 = reservationService.create(
                new ReservationRequest("B", 4L, LocalDateTime.now().plusHours(3), null, "0902", false)
        );
        assertEquals("{\"node_id\":2,\"slot_index\":1,\"is_reserved\":1}", awaitMsg(reserveMsgs, 3000, "Book r2 LED").payload());
        awaitMsg(oledMsgs, 3000, "Book r2 OLED");

        reservationService.cancel(r2.reservationCode(), "B");
        assertEquals("{\"node_id\":2,\"slot_index\":1,\"is_reserved\":0}", awaitMsg(reserveMsgs, 3000, "Cancel r2 LED OFF").payload());
        assertEquals("{\"free_slots\":4,\"text\":\"F1:S1,S2 | F2:S1,S2\"}", awaitMsg(oledMsgs, 3000, "Cancel r2 OLED").payload());
        System.out.println("[CASE 7 PASS] Maintenance start/end + Reservation reject/cancel LED & OLED sync verified.");
    }

    @Test
    void case8_mqttReconnectSyncAllHardwareState_preservesGuidingBlinkAndReservedSolid() throws Exception {
        bridge.stop();
        reserveMsgs.clear();
        oledMsgs.clear();

        spotsById.get(1L).reserve();
        spotsById.get(2L).reserve();
        spotsById.get(3L).startMaintenance();

        ParkingSession activeWalkIn = new ParkingSession(
                "SES-GUIDE-01",
                ParkingSessionType.WALK_IN,
                "User A",
                "0901",
                "29A-111.11",
                spotsById.get(1L),
                usersByCode.get("A"),
                null,
                inClockTime,
                false
        );
        ReflectionTestUtils.setField(activeWalkIn, "id", 102L);
        sessionsByCode.put(activeWalkIn.getSessionCode(), activeWalkIn);

        bridge = createBridge("SpringBoot_Test_BE_Sync_" + UUID.randomUUID().toString().substring(0, 8));
        bridge.start();
        awaitTrue(bridge::isConnected, 5000, "Reconnect bridge failed");

        List<String> syncedLeds = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            syncedLeds.add(awaitMsg(reserveMsgs, 3000, "sync LED #" + i).payload());
        }
        CapturedMsg syncedOled = awaitMsg(oledMsgs, 3000, "sync OLED");

        assertTrue(syncedLeds.contains("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":2}"));
        assertTrue(syncedLeds.contains("{\"node_id\":1,\"slot_index\":1,\"is_reserved\":1}"));
        assertTrue(syncedLeds.contains("{\"node_id\":2,\"slot_index\":0,\"is_reserved\":1}"));
        assertTrue(syncedLeds.contains("{\"node_id\":2,\"slot_index\":1,\"is_reserved\":0}"));
        assertEquals("{\"free_slots\":1,\"text\":\"F1:- | F2:S2\"}", syncedOled.payload());
        System.out.println("[CASE 8 PASS] Reconnect syncAllHardwareState=" + syncedLeds + " | OLED=" + syncedOled.payload());
    }

    @Test
    void case9_fullParkingLot_oledShowsParkingFull() throws Exception {
        spotsById.get(1L).occupy();
        spotsById.get(2L).reserve();
        spotsById.get(3L).occupy();
        spotsById.get(4L).startMaintenance();

        bridge.publishOled();
        CapturedMsg oledFull = awaitMsg(oledMsgs, 3000, "OLED PARKING FULL");
        assertEquals("{\"free_slots\":0,\"text\":\"PARKING FULL!\"}", oledFull.payload());
        System.out.println("[CASE 9 PASS] Full lot OLED=" + oledFull.payload());
    }

    @Test
    void case10_fullEndToEndHardwareLifecycle_offToBlinkToSolidToAutoCheckoutAndPayOut5s() throws Exception {
        // 1. Check-in khách vãng lai qua QR -> LED nhấp nháy (2), mở cổng IN
        ParkingSessionResponse checkedIn = parkingSessionService.checkIn(
                new ParkingSessionCheckInRequest("SMARTPARKING:IN:GATE01", null, null, "A", null, "0901", "29A-111.11", false)
        );
        assertEquals(ParkingSpotStatus.RESERVED, spotsById.get(1L).getStatus());
        assertEquals("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":2}", awaitMsg(reserveMsgs, 3000, "LED blink").payload());
        assertEquals("{\"gate\":\"IN\",\"action\":\"OPEN\"}", awaitMsg(gateCmdMsgs, 3000, "IN gate open").payload());
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S2 | F2:S1,S2\"}", awaitMsg(oledMsgs, 3000, "OLED 3/4").payload());

        // 2. Xe chạy vào ô F1_S1 -> cảm biến báo 1 -> DB chuyển OCCUPIED (trên mạch LED chuyển sáng tĩnh)
        publishFromGateway(TOPIC_SLOTS_STATUS, "{\"node_id\":1,\"slot_code\":\"F1_S1\",\"is_occupied\":1}");
        awaitTrue(() -> spotsById.get(1L).getStatus() == ParkingSpotStatus.OCCUPIED, 3000, "Spot should be OCCUPIED");
        assertEquals("{\"free_slots\":3,\"text\":\"F1:S2 | F2:S1,S2\"}", awaitMsg(oledMsgs, 3000, "OLED after occupy").payload());

        // 3. Xe rời ô F1_S1 (kể cả khi OUT clock đang lùi so với IN clock) -> tự tắt LED, giải phóng ô, tự check-out & tạo hóa đơn
        outClockTime = inClockTime.minusMinutes(10);
        publishFromGateway(TOPIC_SLOTS_STATUS, "{\"node_id\":1,\"slot_code\":\"F1_S1\",\"is_occupied\":0}");

        awaitTrue(
                () -> sessionsByCode.get(checkedIn.sessionCode()).getStatus() == ParkingSessionStatus.AWAITING_PAYMENT,
                3000,
                "Session should auto-transition to AWAITING_PAYMENT when car leaves spot"
        );
        ParkingSession updatedSession = sessionsByCode.get(checkedIn.sessionCode());
        assertNotNull(updatedSession.getCheckOutTime());
        assertTrue(updatedSession.getCheckOutTime().isAfter(updatedSession.getCheckInTime()));
        assertEquals(ParkingSpotStatus.AVAILABLE, spotsById.get(1L).getStatus());

        assertEquals("{\"node_id\":1,\"slot_index\":0,\"is_reserved\":0}", awaitMsg(reserveMsgs, 3000, "LED OFF on departure").payload());
        assertEquals("{\"free_slots\":4,\"text\":\"F1:S1,S2 | F2:S1,S2\"}", awaitMsg(oledMsgs, 3000, "OLED 4/4").payload());
        assertNull(gateCmdMsgs.poll(250, TimeUnit.MILLISECONDS), "OUT gate must wait for payment confirmation");

        assertEquals(1, paymentsByCode.size());
        Payment pending = paymentsByCode.values().iterator().next();
        assertEquals(PaymentStatus.PENDING, pending.getStatus());

        // 4. Bấm thanh toán trên app -> mở cổng OUT ngay & tự đóng sau 5 giây
        long paidAt = System.currentTimeMillis();
        Payment paid = paymentService.confirmPayment(pending.getPaymentCode());
        assertEquals(PaymentStatus.SUCCESS, paid.getStatus());
        assertEquals(ParkingSessionStatus.COMPLETED, updatedSession.getStatus());

        assertEquals("{\"gate\":\"OUT\",\"action\":\"OPEN\"}", awaitMsg(gateCmdMsgs, 3000, "OUT OPEN").payload());
        CapturedMsg outClose = awaitMsg(gateCmdMsgs, 7000, "OUT auto CLOSE");
        assertEquals("{\"gate\":\"OUT\",\"action\":\"CLOSE\"}", outClose.payload());
        long elapsedMs = outClose.receivedAtMs() - paidAt;
        assertTrue(elapsedMs >= 4500 && elapsedMs <= 6500, "Expected ~5000ms OUT auto-close, actual=" + elapsedMs + "ms");
        System.out.println("[CASE 10 PASS] Full E2E lifecycle: OFF -> BLINK(2) -> OCCUPIED -> CAR_LEFT(OFF + AUTO_CHECKOUT) -> PAY(OUT 5s=" + elapsedMs + "ms)");
    }
}
