#include <Arduino.h>
#include <ESP8266WiFi.h>
#include <espnow.h>
extern "C" {
  #include <user_interface.h>
}

// ==========================================
// 1. CẤU HÌNH NODE (ĐỔI NODE_ID = 2 CHO TẦNG 2)
// ==========================================
// #define NODE_ID 1
// const char* SLOT_NAMES[2] = {"F1_S1", "F1_S2"};

// --- Bỏ comment 2 dòng dưới (và comment 2 dòng trên) khi nạp cho Tầng 2 ---
#define NODE_ID 2
const char* SLOT_NAMES[2] = {"F2_S1", "F2_S2"};

const char* WIFI_SSID   = "P701";
uint8_t gatewaySoftApMac[] = {0x30, 0x76, 0xF5, 0xA9, 0xFD, 0x91}; // SoftAP MAC (:91)
uint8_t gatewayStaMac[]    = {0x30, 0x76, 0xF5, 0xA9, 0xFD, 0x90}; // STA MAC (:90)
bool useSoftApMac          = true; // Ưu tiên :91 trên ESP8266; tự đổi nếu FAIL

// ==========================================
// 2. PHẦN CỨNG & THAM SỐ CẢM BIẾN / LED
// ==========================================
const uint8_t TRIG_PINS[2] = {5, 14};   // D1, D5
const uint8_t ECHO_PINS[2] = {4, 12};   // D2, D6
const uint8_t LED_PINS[2]  = {13, 15};  // D7, D8

const float CAR_DETECT_CM           = 7.0;
const unsigned long DEBOUNCE_MS     = 1000;
const unsigned long HEARTBEAT_MS    = 6000;
const unsigned long BLINK_INTERVAL  = 350;  // Tốc độ nhấp nháy LED dẫn đường (ms)

// ==========================================
// 3. CẤU TRÚC GÓI TIN ESP-NOW (KHỚP 100% GATEWAY)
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
  uint8_t is_reserved; // 0 = Tắt, 1 = Đặt trước (Sáng tĩnh), 2 = Chỉ dẫn xe vào (Nhấp nháy)
} struct_slot_cmd;

struct_parking_status outgoingData;
struct_slot_cmd incomingCmd;

bool rawOccupied[2]       = {false, false};
bool confirmedOccupied[2] = {false, false};
uint8_t slotLedMode[2]    = {0, 0}; // 0: Tắt | 1: Đặt trước (Sáng tĩnh) | 2: Dẫn đường (Nhấp nháy)

unsigned long stateTimer[2]     = {0, 0};
unsigned long lastHeartbeatTime = 0;
unsigned long lastBlinkTime     = 0;
bool blinkState                 = false;

// ==========================================
// 4. HÀM HỖ TRỢ & CALLBACK ESP-NOW
// ==========================================
uint8_t* activeGatewayMac() {
  return useSoftApMac ? gatewaySoftApMac : gatewayStaMac;
}

int32_t getWiFiChannel(const char *ssid) {
  int32_t n = WiFi.scanNetworks();
  for (int32_t i = 0; i < n; i++) {
    if (strcmp(ssid, WiFi.SSID(i).c_str()) == 0) return WiFi.channel(i);
  }
  return 1;
}

void updateLEDs() {
  for (uint8_t i = 0; i < 2; i++) {
    if (confirmedOccupied[i] || slotLedMode[i] == 1) {
      // Đã có xe đỗ HOẶC đang đặt trước -> Sáng đứng yên
      digitalWrite(LED_PINS[i], HIGH);
    } else if (slotLedMode[i] == 2) {
      // Xe đang từ cổng chạy vào ô này -> Nhấp nháy dẫn đường
      digitalWrite(LED_PINS[i], blinkState ? HIGH : LOW);
    } else {
      // Trống hoàn toàn -> Tắt
      digitalWrite(LED_PINS[i], LOW);
    }
  }
}

void OnDataSent(uint8_t *mac_addr, uint8_t sendStatus) {
  const char* currentLabel = useSoftApMac ? ":91" : ":90";
  if (sendStatus == 0) {
    Serial.printf("[ESP-NOW] Gui (%s): OK\n", currentLabel);
  } else {
    useSoftApMac = !useSoftApMac;
    Serial.printf("[ESP-NOW] Gui (%s): FAIL -> chuyen sang %s\n",
                  currentLabel, useSoftApMac ? ":91" : ":90");
  }
}

void OnDataRecv(uint8_t *mac, uint8_t *incomingData, uint8_t len) {
  if (len != sizeof(struct_slot_cmd)) return;

  memcpy(&incomingCmd, incomingData, sizeof(incomingCmd));
  if (incomingCmd.node_id == NODE_ID && incomingCmd.slot_index < 2 && incomingCmd.is_reserved <= 2) {
    slotLedMode[incomingCmd.slot_index] = incomingCmd.is_reserved;
    updateLEDs();

    const char* modeText = (incomingCmd.is_reserved == 2) ? "NHAP NHAY (DAN DUONG)" :
                           (incomingCmd.is_reserved == 1) ? "SANG TINH (DAT TRUOC)" : "TAT (OFF)";
    Serial.printf("[CMD] %s -> %s\n", SLOT_NAMES[incomingCmd.slot_index], modeText);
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

  esp_now_send(activeGatewayMac(), (uint8_t *)&outgoingData, sizeof(outgoingData));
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

  wifi_country_t country = {"JP", 1, 13, WIFI_COUNTRY_POLICY_MANUAL};
  wifi_set_country(&country);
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
  esp_now_add_peer(gatewaySoftApMac, ESP_NOW_ROLE_COMBO, channel, NULL, 0);
  esp_now_add_peer(gatewayStaMac, ESP_NOW_ROLE_COMBO, channel, NULL, 0);

  delay(300);
  for (uint8_t i = 0; i < 2; i++) {
    bool initOcc = checkCarPresent(i);
    rawOccupied[i] = confirmedOccupied[i] = initOcc;
    sendSlotStatus(i, confirmedOccupied[i]);
    delay(50);
  }
  updateLEDs();
}

void loop() {
  unsigned long now = millis();

  // 1. Nhịp nhấp nháy chỉ áp dụng cho ô có slotLedMode == 2
  if (now - lastBlinkTime >= BLINK_INTERVAL) {
    lastBlinkTime = now;
    blinkState = !blinkState;
    updateLEDs();
  }

  // 2. Đọc cảm biến siêu âm từng ô đỗ
  for (uint8_t i = 0; i < 2; i++) {
    bool currentDetect = checkCarPresent(i);

    if (currentDetect != rawOccupied[i]) {
      rawOccupied[i] = currentDetect;
      stateTimer[i] = now;
    }

    if ((now - stateTimer[i] >= DEBOUNCE_MS) && (rawOccupied[i] != confirmedOccupied[i])) {
      confirmedOccupied[i] = rawOccupied[i];
      // Dù xe vừa vào ô (hết nhấp nháy -> sáng tĩnh) hay vừa rời ô (tắt hẳn) đều xóa chế độ chờ
      slotLedMode[i] = 0;

      updateLEDs();
      sendSlotStatus(i, confirmedOccupied[i]);
    }
    delay(15);
  }

  // 3. Gửi nhịp đồng bộ định kỳ lên Gateway
  if (now - lastHeartbeatTime >= HEARTBEAT_MS) {
    lastHeartbeatTime = now;
    sendSlotStatus(0, confirmedOccupied[0]);
    delay(20);
    sendSlotStatus(1, confirmedOccupied[1]);
  }
}