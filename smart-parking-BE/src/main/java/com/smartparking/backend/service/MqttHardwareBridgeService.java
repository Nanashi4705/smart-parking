package com.smartparking.backend.service;

import com.smartparking.backend.entity.ParkingSpot;
import com.smartparking.backend.enums.ParkingSpotStatus;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class MqttHardwareBridgeService {

    private static final Logger log = LoggerFactory.getLogger(MqttHardwareBridgeService.class);

    private static final String TOPIC_SUB_SLOTS_STATUS = "parking/slots/status";
    private static final String TOPIC_SUB_GATE_STATUS = "parking/gate/status";
    private static final String TOPIC_PUB_SLOTS_RESERVE = "parking/slots/reserve";
    private static final String TOPIC_PUB_GATE_CMD = "parking/gate/cmd";
    private static final String TOPIC_PUB_GATE_OLED = "parking/gate/oled";

    private static final Pattern SLOT_CODE_PATTERN = Pattern.compile("\"slot_code\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern IS_OCCUPIED_PATTERN = Pattern.compile("\"is_occupied\"\\s*:\\s*(\\d+)");
    private static final Pattern CAR_AT_GATE_PATTERN = Pattern.compile("\"car_at_gate\"\\s*:\\s*(\\d+|true|false)");
    private static final Pattern GATE_STATE_PATTERN = Pattern.compile("\"gate_state\"\\s*:\\s*\"([^\"]+)\"");

    private record HardwareMapping(int nodeId, int slotIndex, String floorCode, String spotCode, String shortLabel) {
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
    private final TransactionTemplate transactionTemplate;

    @Value("${mqtt.enabled:true}")
    private boolean mqttEnabled;

    @Value("${mqtt.broker-url:tcp://127.0.0.1:1883}")
    private String brokerUrl;

    @Value("${mqtt.client-id:SpringBoot_Parking_Backend}")
    private String clientId;

    private MqttClient mqttClient;
    private volatile String gateState = "CLOSED";
    private volatile boolean carAtGate = false;
    private volatile String updatedAt = Instant.now().toString();

    public MqttHardwareBridgeService(
            ParkingSpotRepository spotRepository,
            ReservationRepository reservationRepository,
            TransactionTemplate transactionTemplate
    ) {
        this.spotRepository = spotRepository;
        this.reservationRepository = reservationRepository;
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
                        mqttClient.subscribe(new String[]{TOPIC_SUB_SLOTS_STATUS, TOPIC_SUB_GATE_STATUS}, new int[]{1, 1});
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
        return new BarrierStatusResponse(gateState, carAtGate, isConnected(), updatedAt);
    }

    public BarrierStatusResponse publishGateCommand(String action) {
        String normalized = "OPEN".equalsIgnoreCase(action) ? "OPEN" : "CLOSE";
        gateState = "OPEN".equals(normalized) ? "OPEN" : "CLOSED";
        updatedAt = Instant.now().toString();

        String json = "{\"action\":\"" + normalized + "\"}";
        publish(TOPIC_PUB_GATE_CMD, json);
        return getBarrierStatus();
    }

    public void publishSlotReserve(String floorCode, String spotCode, boolean reserved) {
        HardwareMapping mapping = findHardwareMapping(floorCode, spotCode);
        if (mapping == null) {
            return;
        }
        String json = String.format(
                "{\"node_id\":%d,\"slot_index\":%d,\"is_reserved\":%d}",
                mapping.nodeId(),
                mapping.slotIndex(),
                reserved ? 1 : 0
        );
        publish(TOPIC_PUB_SLOTS_RESERVE, json);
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
            publish(TOPIC_PUB_GATE_OLED, json);
        } catch (Exception ex) {
            log.warn("[MQTT] Failed to publish OLED update: {}", ex.getMessage());
        }
    }

    private void syncAllHardwareState() {
        List<ParkingSpot> spots = spotRepository.findAllByOrderByFloorCodeAscSpotCodeAsc();
        for (ParkingSpot spot : spots) {
            boolean ledOn = spot.getStatus() == ParkingSpotStatus.RESERVED
                    || spot.getStatus() == ParkingSpotStatus.MAINTENANCE;
            publishSlotReserve(spot.getFloorCode(), spot.getSpotCode(), ledOn);
        }
        publishOled();
    }

    private void handleIncomingMessage(String topic, String payload) {
        try {
            if (TOPIC_SUB_SLOTS_STATUS.equals(topic)) {
                handleSlotStatusPayload(payload);
            } else if (TOPIC_SUB_GATE_STATUS.equals(topic)) {
                handleGateStatusPayload(payload);
            }
        } catch (Exception ex) {
            log.warn("[MQTT] Failed to process message on {}: {}", topic, ex.getMessage());
        }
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

        Boolean[] notifyState = transactionTemplate.execute(status -> {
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
                    return new Boolean[]{Boolean.TRUE, null};
                }
            } else {
                // Only transition OCCUPIED -> AVAILABLE/RESERVED; ignore heartbeat 0 on RESERVED/AVAILABLE/MAINTENANCE
                if (spot.getStatus() == ParkingSpotStatus.OCCUPIED) {
                    boolean hasActiveRes = reservationRepository.countActiveReservationsForSpot(spot.getId()) > 0;
                    spot.release(hasActiveRes);
                    spotRepository.saveAndFlush(spot);
                    return new Boolean[]{Boolean.TRUE, hasActiveRes};
                }
            }
            return null;
        });

        if (notifyState != null && Boolean.TRUE.equals(notifyState[0])) {
            if (notifyState[1] != null) {
                publishSlotReserve(mapping.floorCode(), mapping.spotCode(), notifyState[1]);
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
        Matcher gateMatcher = GATE_STATE_PATTERN.matcher(payload);
        if (gateMatcher.find()) {
            String rawGate = gateMatcher.group(1).trim().toUpperCase(Locale.ROOT);
            gateState = "OPEN".equals(rawGate) ? "OPEN" : "CLOSED";
        }
        updatedAt = Instant.now().toString();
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

    private HardwareMapping findHardwareMapping(String floorCode, String spotCode) {
        if (floorCode == null || spotCode == null) {
            return null;
        }
        String key = floorCode.trim().toUpperCase(Locale.ROOT) + ":" + spotCode.trim().toUpperCase(Locale.ROOT);
        return SPOT_KEY_TO_HARDWARE.get(key);
    }

    private String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
