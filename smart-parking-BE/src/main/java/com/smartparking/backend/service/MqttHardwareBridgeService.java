package com.smartparking.backend.service;

import com.smartparking.backend.entity.ParkingSession;
import com.smartparking.backend.entity.ParkingSpot;
import com.smartparking.backend.enums.ParkingSessionStatus;
import com.smartparking.backend.enums.ParkingSpotStatus;
import com.smartparking.backend.repository.ParkingSessionRepository;
import com.smartparking.backend.repository.ParkingSpotRepository;
import com.smartparking.backend.repository.ReservationRepository;
import com.smartparking.backend.response.BarrierStatusResponse;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class MqttHardwareBridgeService {

    private static final Logger log = LoggerFactory.getLogger(MqttHardwareBridgeService.class);

    public static final int LED_OFF = 0;
    public static final int LED_SOLID = 1;
    public static final int LED_GUIDE_BLINK = 2;
    public static final long DEFAULT_OUT_AUTO_CLOSE_MS = 5000L;

    private static final String TOPIC_SUB_SLOTS_STATUS = "parking/slots/status";
    private static final String TOPIC_SUB_GATE_STATUS = "parking/gate/status";
    private static final String TOPIC_PUB_SLOTS_RESERVE = "parking/slots/reserve";
    private static final String TOPIC_PUB_GATE_CMD = "parking/gate/cmd";
    private static final String TOPIC_PUB_GATE_OLED = "parking/gate/oled";

    private static final Pattern SLOT_CODE_PATTERN = Pattern.compile("\"slot_code\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern IS_OCCUPIED_PATTERN = Pattern.compile("\"is_occupied\"\\s*:\\s*(\\d+)");
    private static final Pattern CAR_AT_GATE_PATTERN = Pattern.compile("\"car_at_gate\"\\s*:\\s*(\\d+|true|false)");
    private static final Pattern IN_STATE_PATTERN = Pattern.compile("\"in_state\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern OUT_STATE_PATTERN = Pattern.compile("\"out_state\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern GATE_STATE_PATTERN = Pattern.compile("\"gate_state\"\\s*:\\s*\"([^\"]+)\"");

    private record HardwareMapping(int nodeId, int slotIndex, String floorCode, String spotCode, String shortLabel) {
    }

    private record SlotTransitionResult(
            boolean changed,
            Boolean hasActiveReservation,
            String autoCheckOutSessionCode
    ) {
    }

    private static final Map<String, HardwareMapping> HARDWARE_TO_SPOT = Map.of(
            "F1_S1", new HardwareMapping(1, 0, "B1", "A01", "S1"),
            "F1_S2", new HardwareMapping(1, 1, "B1", "A02", "S2"),
            "F2_S1", new HardwareMapping(2, 0, "B2", "A01", "S1"),
            "F2_S2", new HardwareMapping(2, 1, "B2", "A02", "S2")
    );

    private static final Map<String, HardwareMapping> SPOT_KEY_TO_HARDWARE = Map.of(
            "B1:A01", HARDWARE_TO_SPOT.get("F1_S1"),
            "B1:A02", HARDWARE_TO_SPOT.get("F1_S2"),
            "B2:A01", HARDWARE_TO_SPOT.get("F2_S1"),
            "B2:A02", HARDWARE_TO_SPOT.get("F2_S2")
    );

    private final ParkingSpotRepository spotRepository;
    private final ReservationRepository reservationRepository;
    private final ParkingSessionRepository sessionRepository;
    private final ObjectProvider<ParkingSessionService> sessionServiceProvider;
    private final TransactionTemplate transactionTemplate;
    private final Set<String> guidingSpotKeys = ConcurrentHashMap.newKeySet();
    private final Object outGateLock = new Object();
    private final ScheduledExecutorService gateScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mqtt-out-gate-timer");
        thread.setDaemon(true);
        return thread;
    });

    @Value("${mqtt.enabled:true}")
    private boolean mqttEnabled;

    @Value("${mqtt.broker-url:tcp://127.0.0.1:1883}")
    private String brokerUrl;

    @Value("${mqtt.client-id:SpringBoot_Parking_Backend}")
    private String clientId;

    @Value("${mqtt.topic-prefix:}")
    private String topicPrefix = "";

    private MqttClient mqttClient;
    private ScheduledFuture<?> outAutoCloseFuture;
    private volatile String inGateState = "CLOSED";
    private volatile String outGateState = "CLOSED";
    private volatile boolean carAtGate = false;
    private volatile String updatedAt = Instant.now().toString();

    public MqttHardwareBridgeService(
            ParkingSpotRepository spotRepository,
            ReservationRepository reservationRepository,
            ParkingSessionRepository sessionRepository,
            ObjectProvider<ParkingSessionService> sessionServiceProvider,
            TransactionTemplate transactionTemplate
    ) {
        this.spotRepository = spotRepository;
        this.reservationRepository = reservationRepository;
        this.sessionRepository = sessionRepository;
        this.sessionServiceProvider = sessionServiceProvider;
        this.transactionTemplate = transactionTemplate;
    }

    @PostConstruct
    public void start() {
        if (!mqttEnabled) {
            log.info("[MQTT] Disabled via mqtt.enabled=false");
            return;
        }
        try {
            mqttClient = new MqttClient(brokerUrl, clientId, new MemoryPersistence());
            mqttClient.setCallback(new MqttCallbackExtended() {
                @Override
                public void connectComplete(boolean reconnect, String serverURI) {
                    log.info("[MQTT] {} to {}", reconnect ? "Reconnected" : "Connected", serverURI);
                    try {
                        mqttClient.subscribe(
                                new String[]{
                                        resolveTopic(TOPIC_SUB_SLOTS_STATUS),
                                        resolveTopic(TOPIC_SUB_GATE_STATUS)
                                },
                                new int[]{1, 1}
                        );
                        syncAllHardwareState();
                    } catch (Exception ex) {
                        log.warn("[MQTT] Failed after connect subscribe/sync: {}", ex.getMessage());
                    }
                }

                @Override
                public void connectionLost(Throwable cause) {
                    log.warn("[MQTT] Connection lost: {}", cause != null ? cause.getMessage() : "unknown");
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                    handleIncomingMessage(topic, payload);
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                }
            });

            MqttConnectOptions options = new MqttConnectOptions();
            options.setAutomaticReconnect(true);
            options.setCleanSession(true);
            options.setConnectionTimeout(5);
            mqttClient.connect(options);
        } catch (Exception ex) {
            log.warn("[MQTT] Could not connect to {} at startup (backend remains online): {}", brokerUrl, ex.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        synchronized (outGateLock) {
            if (outAutoCloseFuture != null) {
                outAutoCloseFuture.cancel(false);
                outAutoCloseFuture = null;
            }
        }
        gateScheduler.shutdownNow();
        if (mqttClient != null) {
            try {
                if (mqttClient.isConnected()) {
                    mqttClient.disconnect();
                }
                mqttClient.close();
            } catch (MqttException ex) {
                log.debug("[MQTT] Error closing client: {}", ex.getMessage());
            }
        }
    }

    public boolean isConnected() {
        return mqttClient != null && mqttClient.isConnected();
    }

    public BarrierStatusResponse getBarrierStatus() {
        return new BarrierStatusResponse(inGateState, outGateState, inGateState, carAtGate, isConnected(), updatedAt);
    }

    public BarrierStatusResponse publishGateCommand(String action) {
        return publishGateCommand("IN", action);
    }

    public BarrierStatusResponse publishGateCommand(String gate, String action) {
        String normalizedGate = "OUT".equalsIgnoreCase(gate) ? "OUT" : "IN";
        String normalizedAction = "OPEN".equalsIgnoreCase(action) ? "OPEN" : "CLOSE";
        if ("OUT".equals(normalizedGate)) {
            synchronized (outGateLock) {
                if (outAutoCloseFuture != null) {
                    outAutoCloseFuture.cancel(false);
                    outAutoCloseFuture = null;
                }
                sendGateCommand(normalizedGate, normalizedAction);
            }
        } else {
            sendGateCommand(normalizedGate, normalizedAction);
        }
        return getBarrierStatus();
    }

    public BarrierStatusResponse openOutGateTemporarily(long delayMs) {
        long safeDelayMs = Math.max(1000L, delayMs);
        synchronized (outGateLock) {
            if (outAutoCloseFuture != null) {
                outAutoCloseFuture.cancel(false);
                outAutoCloseFuture = null;
            }
            sendGateCommand("OUT", "OPEN");
            final ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
            holder[0] = gateScheduler.schedule(() -> {
                try {
                    synchronized (outGateLock) {
                        if (outAutoCloseFuture != holder[0]) {
                            return;
                        }
                        sendGateCommand("OUT", "CLOSE");
                        outAutoCloseFuture = null;
                    }
                } catch (Throwable ex) {
                    log.warn("[MQTT] Failed auto-closing OUT gate: {}", ex.getMessage());
                }
            }, safeDelayMs, TimeUnit.MILLISECONDS);
            outAutoCloseFuture = holder[0];
        }
        return getBarrierStatus();
    }

    private void sendGateCommand(String normalizedGate, String normalizedAction) {
        String state = "OPEN".equals(normalizedAction) ? "OPEN" : "CLOSED";
        if ("OUT".equals(normalizedGate)) {
            outGateState = state;
        } else {
            inGateState = state;
        }
        updatedAt = Instant.now().toString();

        String json = String.format("{\"gate\":\"%s\",\"action\":\"%s\"}", normalizedGate, normalizedAction);
        publish(resolveTopic(TOPIC_PUB_GATE_CMD), json);
    }

    public void publishSlotReserve(String floorCode, String spotCode, boolean reserved) {
        publishSlotLedMode(floorCode, spotCode, reserved ? LED_SOLID : LED_OFF);
    }

    public void publishSlotLedMode(String floorCode, String spotCode, int ledMode) {
        int normalizedMode = Math.max(LED_OFF, Math.min(LED_GUIDE_BLINK, ledMode));
        String spotKey = buildSpotKey(floorCode, spotCode);
        if (spotKey != null) {
            if (normalizedMode == LED_GUIDE_BLINK) {
                guidingSpotKeys.add(spotKey);
            } else {
                guidingSpotKeys.remove(spotKey);
            }
        }

        HardwareMapping mapping = findHardwareMapping(floorCode, spotCode);
        if (mapping == null) {
            return;
        }
        String json = String.format(
                "{\"node_id\":%d,\"slot_index\":%d,\"is_reserved\":%d}",
                mapping.nodeId(),
                mapping.slotIndex(),
                normalizedMode
        );
        publish(resolveTopic(TOPIC_PUB_SLOTS_RESERVE), json);
    }

    public void publishOled() {
        try {
            List<ParkingSpot> spots = spotRepository.findAllByOrderByFloorCodeAscSpotCodeAsc();
            List<String> f1Free = new ArrayList<>();
            List<String> f2Free = new ArrayList<>();
            int freeSlots = 0;

            for (ParkingSpot spot : spots) {
                if (spot.getStatus() == ParkingSpotStatus.AVAILABLE) {
                    freeSlots++;
                    HardwareMapping mapping = findHardwareMapping(spot.getFloorCode(), spot.getSpotCode());
                    if (mapping != null) {
                        if (mapping.nodeId() == 1) {
                            f1Free.add(mapping.shortLabel());
                        } else if (mapping.nodeId() == 2) {
                            f2Free.add(mapping.shortLabel());
                        }
                    }
                }
            }

            String text;
            if (freeSlots == 0) {
                text = "PARKING FULL!";
            } else {
                String f1Str = f1Free.isEmpty() ? "-" : String.join(",", f1Free);
                String f2Str = f2Free.isEmpty() ? "-" : String.join(",", f2Free);
                text = "F1:" + f1Str + " | F2:" + f2Str;
            }
            if (text.length() > 30) {
                text = text.substring(0, 30);
            }

            String json = String.format("{\"free_slots\":%d,\"text\":\"%s\"}", freeSlots, escapeJson(text));
            publish(resolveTopic(TOPIC_PUB_GATE_OLED), json);
        } catch (Exception ex) {
            log.warn("[MQTT] Failed to publish OLED update: {}", ex.getMessage());
        }
    }

    private void syncAllHardwareState() {
        List<ParkingSpot> spots = spotRepository.findAllByOrderByFloorCodeAscSpotCodeAsc();
        for (ParkingSpot spot : spots) {
            int mode = LED_OFF;
            if (spot.getStatus() == ParkingSpotStatus.MAINTENANCE) {
                mode = LED_SOLID;
            } else if (spot.getStatus() == ParkingSpotStatus.RESERVED) {
                String spotKey = buildSpotKey(spot.getFloorCode(), spot.getSpotCode());
                boolean isGuiding = (spotKey != null && guidingSpotKeys.contains(spotKey))
                        || sessionRepository.existsBySpot_IdAndStatusIn(
                                spot.getId(),
                                List.of(ParkingSessionStatus.ACTIVE)
                        );
                mode = isGuiding ? LED_GUIDE_BLINK : LED_SOLID;
            }
            publishSlotLedMode(spot.getFloorCode(), spot.getSpotCode(), mode);
        }
        publishOled();
    }

    private void handleIncomingMessage(String topic, String payload) {
        try {
            if (resolveTopic(TOPIC_SUB_SLOTS_STATUS).equals(topic)) {
                handleSlotStatusPayload(payload);
            } else if (resolveTopic(TOPIC_SUB_GATE_STATUS).equals(topic)) {
                handleGateStatusPayload(payload);
            }
        } catch (Exception ex) {
            log.warn("[MQTT] Failed to process message on {}: {}", topic, ex.getMessage());
        }
    }

    private String resolveTopic(String baseTopic) {
        if (topicPrefix == null || topicPrefix.isBlank()) {
            return baseTopic;
        }
        return topicPrefix + baseTopic;
    }

    private void handleSlotStatusPayload(String payload) {
        Matcher codeMatcher = SLOT_CODE_PATTERN.matcher(payload);
        Matcher occMatcher = IS_OCCUPIED_PATTERN.matcher(payload);
        if (!codeMatcher.find() || !occMatcher.find()) {
            return;
        }

        String hwCode = codeMatcher.group(1).trim().toUpperCase(Locale.ROOT);
        boolean occupied = Integer.parseInt(occMatcher.group(1)) != 0;
        HardwareMapping mapping = HARDWARE_TO_SPOT.get(hwCode);
        if (mapping == null) {
            return;
        }

        String spotKey = buildSpotKey(mapping.floorCode(), mapping.spotCode());
        if (occupied && spotKey != null) {
            guidingSpotKeys.remove(spotKey);
        }

        SlotTransitionResult transition = transactionTemplate.execute(status -> {
            Optional<ParkingSpot> opt = spotRepository.findByFloorCodeAndSpotCode(
                    mapping.floorCode(),
                    mapping.spotCode()
            );
            if (opt.isEmpty()) {
                return null;
            }

            ParkingSpot spot = spotRepository.findByIdForUpdate(opt.get().getId()).orElse(null);
            if (spot == null) {
                return null;
            }

            if (occupied) {
                if (spot.getStatus() == ParkingSpotStatus.AVAILABLE || spot.getStatus() == ParkingSpotStatus.RESERVED) {
                    spot.occupy();
                    spotRepository.saveAndFlush(spot);
                    return new SlotTransitionResult(true, null, null);
                }
            } else {
                // Only transition OCCUPIED -> AVAILABLE/RESERVED; ignore heartbeat 0 on RESERVED/AVAILABLE/MAINTENANCE
                if (spot.getStatus() == ParkingSpotStatus.OCCUPIED) {
                    Optional<ParkingSession> activeSession =
                            sessionRepository.findFirstBySpot_IdAndStatusOrderByCheckInTimeDesc(
                                    spot.getId(),
                                    ParkingSessionStatus.ACTIVE
                            );
                    if (activeSession.isPresent() && sessionServiceProvider.getIfAvailable() != null) {
                        return new SlotTransitionResult(false, null, activeSession.get().getSessionCode());
                    }

                    boolean hasActiveRes = reservationRepository.countActiveReservationsForSpot(spot.getId()) > 0;
                    spot.release(hasActiveRes);
                    spotRepository.saveAndFlush(spot);
                    return new SlotTransitionResult(true, hasActiveRes, null);
                }
            }
            return null;
        });

        if (transition == null) {
            return;
        }

        if (transition.autoCheckOutSessionCode() != null) {
            if (spotKey != null) {
                guidingSpotKeys.remove(spotKey);
            }
            ParkingSessionService sessionService = sessionServiceProvider.getIfAvailable();
            if (sessionService != null) {
                try {
                    sessionService.checkOutFromHardware(transition.autoCheckOutSessionCode());
                    log.info(
                            "[MQTT] Auto check-out session {} when car left {}:{}",
                            transition.autoCheckOutSessionCode(),
                            mapping.floorCode(),
                            mapping.spotCode()
                    );
                } catch (Exception ex) {
                    log.warn(
                            "[MQTT] Failed auto check-out session {} on {}:{} -> {}",
                            transition.autoCheckOutSessionCode(),
                            mapping.floorCode(),
                            mapping.spotCode(),
                            ex.getMessage()
                    );
                }
            }
            return;
        }

        if (transition.changed()) {
            if (!occupied && spotKey != null) {
                guidingSpotKeys.remove(spotKey);
            }
            if (transition.hasActiveReservation() != null) {
                publishSlotLedMode(
                        mapping.floorCode(),
                        mapping.spotCode(),
                        Boolean.TRUE.equals(transition.hasActiveReservation()) ? LED_SOLID : LED_OFF
                );
            }
            publishOled();
        }
    }

    private void handleGateStatusPayload(String payload) {
        Matcher carMatcher = CAR_AT_GATE_PATTERN.matcher(payload);
        if (carMatcher.find()) {
            String raw = carMatcher.group(1);
            carAtGate = "1".equals(raw) || "true".equalsIgnoreCase(raw);
        }

        Matcher inMatcher = IN_STATE_PATTERN.matcher(payload);
        if (inMatcher.find()) {
            inGateState = normalizeGateState(inMatcher.group(1));
        } else {
            Matcher gateMatcher = GATE_STATE_PATTERN.matcher(payload);
            if (gateMatcher.find()) {
                inGateState = normalizeGateState(gateMatcher.group(1));
            }
        }

        Matcher outMatcher = OUT_STATE_PATTERN.matcher(payload);
        if (outMatcher.find()) {
            outGateState = normalizeGateState(outMatcher.group(1));
        }

        updatedAt = Instant.now().toString();
    }

    private String normalizeGateState(String rawState) {
        String normalized = rawState.trim().toUpperCase(Locale.ROOT);
        return "OPEN".equals(normalized) ? "OPEN" : "CLOSED";
    }

    private void publish(String topic, String jsonPayload) {
        if (!mqttEnabled || !isConnected()) {
            log.debug("[MQTT] Skip publish to {} (not connected)", topic);
            return;
        }
        try {
            MqttMessage msg = new MqttMessage(jsonPayload.getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            mqttClient.publish(topic, msg);
            log.debug("[MQTT TX] {} -> {}", topic, jsonPayload);
        } catch (MqttException ex) {
            log.warn("[MQTT] Failed publishing to {}: {}", topic, ex.getMessage());
        }
    }

    private String buildSpotKey(String floorCode, String spotCode) {
        if (floorCode == null || spotCode == null) {
            return null;
        }
        return floorCode.trim().toUpperCase(Locale.ROOT) + ":" + spotCode.trim().toUpperCase(Locale.ROOT);
    }

    private HardwareMapping findHardwareMapping(String floorCode, String spotCode) {
        String key = buildSpotKey(floorCode, spotCode);
        return key != null ? SPOT_KEY_TO_HARDWARE.get(key) : null;
    }

    private String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
