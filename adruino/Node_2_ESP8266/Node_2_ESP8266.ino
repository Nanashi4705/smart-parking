#include <Arduino.h>
#include <ESP8266WiFi.h>
#include <espnow.h>

// ==========================================
// 1. CẤU HÌNH NODE (ĐỔI NODE_ID = 2 CHO TẦNG 2)
// ==========================================
//#define NODE_ID 1
//const char* SLOT_NAMES[2] = {"F1_S1", "F1_S2"};

#define NODE_ID 2
const char* SLOT_NAMES[2] = {"F2_S1", "F2_S2"};

const char* WIFI_SSID   = "P701";
uint8_t gatewayMac[]    = {0x30, 0x76, 0xF5, 0xA9, 0xFD, 0x91}; // SoftAP MAC của Gateway

// ==========================================
// 2. PHẦN CỨNG & THAM SỐ CẢM BIẾN
// ==========================================
const uint8_t TRIG_PINS[2] = {5, 14};   // D1, D5
const uint8_t ECHO_PINS[2] = {4, 12};   // D2, D6
const uint8_t LED_PINS[2]  = {13, 15};  // D7, D8

const float CAR_DETECT_CM           = 15.0;
const unsigned long DEBOUNCE_MS     = 1000;
const unsigned long HEARTBEAT_MS    = 8000;

// ==========================================
// 3. CẤU TRÚC GÓI TIN ESP-NOW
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

struct_parking_status outgoingData;
struct_slot_cmd incomingCmd;

bool rawOccupied[2]       = {false, false};
bool confirmedOccupied[2] = {false, false};
bool isReserved[2]        = {false, false};
unsigned long stateTimer[2]     = {0, 0};
unsigned long lastHeartbeatTime = 0;

// ==========================================
// 4. HÀM HỖ TRỢ & CALLBACK ESP-NOW
// ==========================================
int32_t getWiFiChannel(const char *ssid) {
  int32_t n = WiFi.scanNetworks();
  for (int32_t i = 0; i < n; i++) {
    if (strcmp(ssid, WiFi.SSID(i).c_str()) == 0) return WiFi.channel(i);
  }
  return 1;
}

void updateLEDs() {
  for (uint8_t i = 0; i < 2; i++) {
    digitalWrite(LED_PINS[i], (confirmedOccupied[i] || isReserved[i]) ? HIGH : LOW);
  }
}

void OnDataSent(uint8_t *mac_addr, uint8_t sendStatus) {
  Serial.printf("[ESP-NOW] Gui: %s\n", sendStatus == 0 ? "OK" : "FAIL");
}

void OnDataRecv(uint8_t *mac, uint8_t *incomingData, uint8_t len) {
  if (len != sizeof(struct_slot_cmd)) return;

  memcpy(&incomingCmd, incomingData, sizeof(incomingCmd));
  if (incomingCmd.node_id == NODE_ID && incomingCmd.slot_index < 2) {
    isReserved[incomingCmd.slot_index] = (incomingCmd.is_reserved == 1);
    updateLEDs();
    Serial.printf("[CMD] %s -> Dat truoc: %s\n",
                  SLOT_NAMES[incomingCmd.slot_index],
                  isReserved[incomingCmd.slot_index] ? "BAT (ON)" : "TAT (OFF)");
  }
}

bool checkCarPresent(uint8_t idx) {
  digitalWrite(TRIG_PINS[idx], LOW);
  delayMicroseconds(2);
  digitalWrite(TRIG_PINS[idx], HIGH);
  delayMicroseconds(10);
  digitalWrite(TRIG_PINS[idx], LOW);

  long duration = pulseIn(ECHO_PINS[idx], HIGH, 15000);
  if (duration == 0) return false;

  float dist = duration * 0.0343 / 2.0;
  return (dist > 0.5 && dist < CAR_DETECT_CM);
}

void sendSlotStatus(uint8_t idx, bool occupied) {
  outgoingData.node_id     = NODE_ID;
  outgoingData.slot_index  = idx;
  outgoingData.is_occupied = occupied ? 1 : 0;
  strncpy(outgoingData.slot_code, SLOT_NAMES[idx], sizeof(outgoingData.slot_code));

  esp_now_send(gatewayMac, (uint8_t *)&outgoingData, sizeof(outgoingData));
  Serial.printf("[SENSOR] %s -> %s\n", SLOT_NAMES[idx], occupied ? "CO XE (1)" : "TRONG (0)");
}

// ==========================================
// 5. SETUP & LOOP
// ==========================================
void setup() {
  Serial.begin(115200);
  Serial.printf("\n--- NODE BAI DO TANG %d ---\n", NODE_ID);

  for (uint8_t i = 0; i < 2; i++) {
    pinMode(TRIG_PINS[i], OUTPUT);
    pinMode(ECHO_PINS[i], INPUT);
    pinMode(LED_PINS[i], OUTPUT);
    digitalWrite(LED_PINS[i], LOW);
  }

  WiFi.mode(WIFI_STA);
  WiFi.setSleepMode(WIFI_NONE_SLEEP);
  WiFi.disconnect();
  Serial.printf("MAC Node: %s\n", WiFi.macAddress().c_str());

  int32_t channel = getWiFiChannel(WIFI_SSID);
  wifi_promiscuous_enable(1);
  wifi_set_channel(channel);
  wifi_promiscuous_enable(0);
  Serial.printf("Channel: %d\n", channel);

  if (esp_now_init() != 0) ESP.restart();

  esp_now_set_self_role(ESP_NOW_ROLE_COMBO);
  esp_now_register_send_cb(OnDataSent);
  esp_now_register_recv_cb(OnDataRecv);
  esp_now_add_peer(gatewayMac, ESP_NOW_ROLE_COMBO, 0, NULL, 0);

  delay(300);
  sendSlotStatus(0, false);
  delay(50);
  sendSlotStatus(1, false);
}

void loop() {
  unsigned long now = millis();

  for (uint8_t i = 0; i < 2; i++) {
    bool currentDetect = checkCarPresent(i);

    if (currentDetect != rawOccupied[i]) {
      rawOccupied[i] = currentDetect;
      stateTimer[i] = now;
    }

    if ((now - stateTimer[i] >= DEBOUNCE_MS) && (rawOccupied[i] != confirmedOccupied[i])) {
      confirmedOccupied[i] = rawOccupied[i];
      if (!confirmedOccupied[i]) isReserved[i] = false;

      updateLEDs();
      sendSlotStatus(i, confirmedOccupied[i]);
    }
    delay(15);
  }

  if (now - lastHeartbeatTime >= HEARTBEAT_MS) {
    lastHeartbeatTime = now;
    sendSlotStatus(0, confirmedOccupied[0]);
    delay(20);
    sendSlotStatus(1, confirmedOccupied[1]);
  }
}