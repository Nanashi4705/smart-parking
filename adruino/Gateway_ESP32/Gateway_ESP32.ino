#include <Arduino.h>
#include <WiFi.h>
#include <esp_now.h>
#include <esp_wifi.h>
#include <PubSubClient.h>
#include <ArduinoJson.h>

// ==========================================
// 1. CẤU HÌNH WI-FI, MQTT & MAC CÁC NODE
// ==========================================
const char* WIFI_SSID      = "P701";
const char* WIFI_PASSWORD  = "123456788";
const char* MQTT_SERVER    = "192.168.0.198"; // Đổi thành IPv4 máy tính chạy Mosquitto
const int   MQTT_PORT      = 1883;
const char* MQTT_CLIENT_ID = "ESP32_Parking_Gateway";

uint8_t nodeFloor1Mac[] = {0x3C, 0x61, 0x05, 0xDD, 0xD6, 0x4A}; // ESP8266 Tầng 1
uint8_t nodeFloor2Mac[] = {0x50, 0x02, 0x91, 0x7A, 0xAC, 0x38}; // ESP8266 Tầng 2
uint8_t nodeGateMac[]   = {0xB4, 0xBF, 0xE9, 0xE7, 0xDC, 0xD0}; // ESP32 Node Cổng

// ==========================================
// 2. TOPIC MQTT
// ==========================================
const char* TOPIC_PUB_SLOT_STATUS  = "parking/slots/status";
const char* TOPIC_PUB_GATE_STATUS  = "parking/gate/status";
const char* TOPIC_SUB_SLOT_RESERVE = "parking/slots/reserve";
const char* TOPIC_SUB_GATE_CMD     = "parking/gate/cmd";
const char* TOPIC_SUB_GATE_OLED    = "parking/gate/oled";

// ==========================================
// 3. CẤU TRÚC GÓI TIN ESP-NOW (KHỚP 100% NODE CỔNG MỚI)
// ==========================================
typedef struct {
  uint8_t node_id;
  uint8_t slot_index;
  char slot_code[8];
  uint8_t is_occupied;
} struct_parking_status;

typedef struct {
  uint8_t node_id;
  uint8_t slot_index;
  uint8_t is_reserved;
} struct_slot_cmd;

typedef struct {
  uint8_t car_at_gate;   // 0 = Không có xe ở cổng IN, 1 = Có xe ở cổng IN
  uint8_t in_state;      // Cổng IN:  0 = CLOSED, 1 = OPEN
  uint8_t out_state;     // Cổng OUT: 0 = CLOSED, 1 = OPEN
} struct_gate_status;

typedef struct {
  uint8_t cmd_type;      // 1 = Barrier, 2 = OLED
  uint8_t gate_id;       // 1 = Cổng IN, 2 = Cổng OUT
  uint8_t gate_action;   // 1 = OPEN, 0 = CLOSE
  uint8_t free_slots;
  char oled_text[31];
} struct_gate_downlink;

QueueHandle_t slotQueue;
QueueHandle_t gateQueue;
WiFiClient espClient;
PubSubClient mqttClient(espClient);

// ==========================================
// 4. ESP-NOW: ĐĂNG KÝ PEER, GỬI & NHẬN
// ==========================================
bool registerEspNowPeer(const uint8_t* peerMac) {
  if (esp_now_is_peer_exist(peerMac)) return true;

  esp_now_peer_info_t peerInfo = {};
  memcpy(peerInfo.peer_addr, peerMac, 6);
  peerInfo.channel = 0;
  peerInfo.ifidx   = WIFI_IF_STA;
  peerInfo.encrypt = false;

  esp_err_t res = esp_now_add_peer(&peerInfo);
  Serial.printf("[PEER] %02X:%02X:%02X:%02X:%02X:%02X -> %s\n",
                peerMac[0], peerMac[1], peerMac[2], peerMac[3], peerMac[4], peerMac[5],
                esp_err_to_name(res));
  return (res == ESP_OK);
}

void sendToNode(const uint8_t* targetMac, const struct_slot_cmd* cmd) {
  esp_err_t res = esp_now_send(targetMac, (const uint8_t*)cmd, sizeof(struct_slot_cmd));
  Serial.printf("[TX->NODE %d] O %d | Dat truoc: %d (%s)\n",
                cmd->node_id, cmd->slot_index, cmd->is_reserved, esp_err_to_name(res));
}

void sendToGate(const struct_gate_downlink* msg) {
  esp_err_t res = esp_now_send(nodeGateMac, (const uint8_t*)msg, sizeof(struct_gate_downlink));
  Serial.printf("[TX->GATE] Cmd %d | Gate %d | Action %d (%s)\n",
                msg->cmd_type, msg->gate_id, msg->gate_action, esp_err_to_name(res));
}

void OnDataRecv(const esp_now_recv_info_t* info, const uint8_t* incomingData, int len) {
  if (len == sizeof(struct_parking_status) && slotQueue != NULL) {
    struct_parking_status slotData;
    memcpy(&slotData, incomingData, sizeof(slotData));
    xQueueSend(slotQueue, &slotData, 0);
  } 
  else if (len == sizeof(struct_gate_status) && gateQueue != NULL) {
    struct_gate_status gateData;
    memcpy(&gateData, incomingData, sizeof(gateData));
    xQueueSend(gateQueue, &gateData, 0);
  }
}

void OnDataSent(const wifi_tx_info_t* tx_info, esp_now_send_status_t status) {
  Serial.printf("[ESP-NOW ACK] %s\n", status == ESP_NOW_SEND_SUCCESS ? "SUCCESS" : "FAIL");
}

// ==========================================
// 5. WI-FI & MQTT
// ==========================================
void setupWiFi() {
  WiFi.mode(WIFI_AP_STA);
  WiFi.setSleep(false);
  esp_wifi_set_ps(WIFI_PS_NONE);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  Serial.print("Dang ket noi Wi-Fi");
  while (WiFi.status() != WL_CONNECTED) {
    delay(500);
    Serial.print(".");
  }
  WiFi.setSleep(false);
  esp_wifi_set_ps(WIFI_PS_NONE);
  Serial.printf("\n[WIFI] Connected | STA MAC: %s | SoftAP MAC: %s | Channel: %d\n",
                WiFi.macAddress().c_str(), WiFi.softAPmacAddress().c_str(), WiFi.channel());
}

void mqttCallback(char* topic, byte* payload, unsigned int length) {
  StaticJsonDocument<256> doc;
  if (deserializeJson(doc, payload, length)) return;

  if (strcmp(topic, TOPIC_SUB_SLOT_RESERVE) == 0) {
    struct_slot_cmd cmd = {};
    cmd.node_id     = doc["node_id"] | 0;
    cmd.slot_index  = doc["slot_index"] | 0;
    cmd.is_reserved = doc["is_reserved"] | 0;

    if ((cmd.node_id == 1 || cmd.node_id == 2) && cmd.slot_index < 2 && cmd.is_reserved <= 2) {
      sendToNode((cmd.node_id == 1) ? nodeFloor1Mac : nodeFloor2Mac, &cmd);
    }
  }
  else if (strcmp(topic, TOPIC_SUB_GATE_CMD) == 0) {
    const char* gate   = doc["gate"] | "IN"; // Mặc định "IN" nếu không truyền trường "gate"
    const char* action = doc["action"];

    if (action && (strcmp(action, "OPEN") == 0 || strcmp(action, "CLOSE") == 0)) {
      struct_gate_downlink msg = {};
      msg.cmd_type    = 1;
      msg.gate_id     = (strcmp(gate, "OUT") == 0) ? 2 : 1;
      msg.gate_action = (strcmp(action, "OPEN") == 0) ? 1 : 0;
      sendToGate(&msg);
    }
  }
  else if (strcmp(topic, TOPIC_SUB_GATE_OLED) == 0) {
    struct_gate_downlink msg = {};
    msg.cmd_type   = 2;
    msg.free_slots = doc["free_slots"] | 0;
    strncpy(msg.oled_text, doc["text"] | "", sizeof(msg.oled_text) - 1);
    sendToGate(&msg);
  }
}

void reconnectMQTT() {
  static unsigned long lastAttempt = 0;
  if (!mqttClient.connected() && (millis() - lastAttempt > 3000)) {
    lastAttempt = millis();
    if (mqttClient.connect(MQTT_CLIENT_ID)) {
      Serial.println("[MQTT] Broker Connected!");
      mqttClient.subscribe(TOPIC_SUB_SLOT_RESERVE);
      mqttClient.subscribe(TOPIC_SUB_GATE_CMD);
      mqttClient.subscribe(TOPIC_SUB_GATE_OLED);
    }
  }
}

// ==========================================
// 6. XỬ LÝ QUEUE & SERIAL TEST
// ==========================================
void processQueues() {
  struct_parking_status receivedSlot;
  while (xQueueReceive(slotQueue, &receivedSlot, 0) == pdTRUE) {
    StaticJsonDocument<128> doc;
    doc["node_id"]     = receivedSlot.node_id;
    doc["slot_code"]   = receivedSlot.slot_code;
    doc["is_occupied"] = receivedSlot.is_occupied;

    char buf[128];
    serializeJson(doc, buf, sizeof(buf));
    Serial.printf("[RX<-TANG %d] %s = %d\n",
                  receivedSlot.node_id, receivedSlot.slot_code, receivedSlot.is_occupied);

    if (mqttClient.connected()) mqttClient.publish(TOPIC_PUB_SLOT_STATUS, buf);
  }

  struct_gate_status receivedGate;
  while (xQueueReceive(gateQueue, &receivedGate, 0) == pdTRUE) {
    StaticJsonDocument<160> doc;
    doc["car_at_gate"] = receivedGate.car_at_gate;
    doc["in_state"]    = (receivedGate.in_state == 1) ? "OPEN" : "CLOSED";
    doc["out_state"]   = (receivedGate.out_state == 1) ? "OPEN" : "CLOSED";

    char buf[160];
    serializeJson(doc, buf, sizeof(buf));
    Serial.printf("[RX<-GATE] Car: %d | IN: %s | OUT: %s\n",
                  receivedGate.car_at_gate,
                  receivedGate.in_state ? "OPEN" : "CLOSED",
                  receivedGate.out_state ? "OPEN" : "CLOSED");

    if (mqttClient.connected()) mqttClient.publish(TOPIC_PUB_GATE_STATUS, buf);
  }
}

void processSerialCommand() {
  if (Serial.available() <= 0) return;

  int nodeId   = Serial.parseInt();
  int slotIdx  = Serial.parseInt();
  int resState = Serial.parseInt();
  while (Serial.available()) Serial.read();

  if ((nodeId == 1 || nodeId == 2) && (slotIdx == 0 || slotIdx == 1) && (resState >= 0 && resState <= 2)) {
    struct_slot_cmd cmd = {(uint8_t)nodeId, (uint8_t)slotIdx, (uint8_t)resState};
    sendToNode((nodeId == 1) ? nodeFloor1Mac : nodeFloor2Mac, &cmd);
  } else {
    Serial.println("[TEST] Cu phap: <tang 1|2> <o 0|1> <trang_thai 0|1|2>");
  }
}

// ==========================================
// 7. SETUP & LOOP
// ==========================================
void setup() {
  Serial.begin(115200);
  slotQueue = xQueueCreate(10, sizeof(struct_parking_status));
  gateQueue = xQueueCreate(10, sizeof(struct_gate_status));
  if (!slotQueue || !gateQueue) ESP.restart();

  setupWiFi();

  if (esp_now_init() != ESP_OK) ESP.restart();
  esp_now_register_recv_cb(OnDataRecv);
  esp_now_register_send_cb(OnDataSent);

  registerEspNowPeer(nodeFloor1Mac);
  registerEspNowPeer(nodeFloor2Mac);
  registerEspNowPeer(nodeGateMac);

  mqttClient.setServer(MQTT_SERVER, MQTT_PORT);
  mqttClient.setCallback(mqttCallback);
  mqttClient.setBufferSize(256);

  Serial.println("[SYSTEM] Gateway Ready!");
}

void loop() {
  if (!mqttClient.connected()) reconnectMQTT();
  else mqttClient.loop();

  processQueues();
  processSerialCommand();
}