#include <Arduino.h>
#include <WiFi.h>
#include <esp_now.h>
#include <esp_wifi.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <ESP32Servo.h>

// ==========================================
// 1. CẤU HÌNH MẠNG & ĐỊA CHỈ MAC GATEWAY
// ==========================================
const char* WIFI_SSID   = "P701"; // Để tự dò đúng Wi-Fi Channel của Gateway
uint8_t gatewayMac[]    = {0x30, 0x76, 0xF5, 0xA9, 0xFD, 0x90}; // STA MAC (:90) của Gateway

// ==========================================
// 2. CHÂN PHẦN CỨNG & THAM SỐ
// ==========================================
#define TRIG_PIN        5
#define ECHO_PIN        18
#define SERVO_PIN       19
#define SCREEN_WIDTH    128
#define SCREEN_HEIGHT   64

const float CAR_GATE_CM         = 12.0; // Ngưỡng phát hiện xe đứng trước cổng
const int   ANGLE_CLOSED        = 0;    // Góc Servo khi đóng barrier (chỉnh lại 0 hoặc 90 tùy cách lắp cần)
const int   ANGLE_OPEN          = 90;   // Góc Servo khi mở barrier
const unsigned long AUTO_CLOSE_DELAY_MS = 2500; // Xe qua khỏi cổng 2.5s thì tự hạ barrier

Adafruit_SSD1306 display(SCREEN_WIDTH, SCREEN_HEIGHT, &Wire, -1);
Servo barrierServo;

// ==========================================
// 3. CẤU TRÚC GÓI TIN ESP-NOW (KHỚP 100% GATEWAY)
// ==========================================
typedef struct {
  uint8_t car_at_gate;   // 0 = Không có xe, 1 = Có xe ở cổng
  uint8_t gate_state;    // 0 = CLOSED, 1 = OPEN
} struct_gate_status;

typedef struct {
  uint8_t cmd_type;      // 1 = Điều khiển barrier, 2 = Cập nhật OLED
  uint8_t gate_action;   // 1 = OPEN, 0 = CLOSE
  uint8_t free_slots;    // Tổng chỗ trống
  char oled_text[31];    // Chuỗi vị trí trống (VD: "F1: S1,S2 | F2: S1")
} struct_gate_downlink;

QueueHandle_t downlinkQueue;

bool carAtGate       = false;
bool isGateOpen      = false;
bool carPassedThrough = false;
unsigned long carLeftTimer = 0;

uint8_t currentFreeSlots = 4;
char currentOledText[31] = "F1: S1,S2 | F2: S1,S2";

// ==========================================
// 4. HIỂN THỊ OLED & ĐIỀU KHIỂN BARRIER
// ==========================================
void updateOLED() {
  display.clearDisplay();
  display.setTextColor(SSD1306_WHITE);

  // Tiêu đề
  display.setTextSize(1);
  display.setCursor(16, 0);
  display.println("SMART PARKING IOT");
  display.drawLine(0, 10, 128, 10, SSD1306_WHITE);

  // Số chỗ trống
  display.setCursor(0, 15);
  display.printf("Available: %d / 4", currentFreeSlots);

  // Danh sách ô trống
  display.setCursor(0, 28);
  if (currentFreeSlots == 0) {
    display.println("PARKING FULL!");
  } else {
    display.println(currentOledText);
  }

  // Trạng thái cổng dưới cùng
  display.drawLine(0, 50, 128, 50, SSD1306_WHITE);
  display.setCursor(0, 54);
  display.printf("Gate:%s | Car:%s",
                 isGateOpen ? "OPEN" : "CLOSE",
                 carAtGate ? "YES" : "NO");

  display.display();
}

void sendGateStatus() {
  struct_gate_status statusMsg;
  statusMsg.car_at_gate = carAtGate ? 1 : 0;
  statusMsg.gate_state  = isGateOpen ? 1 : 0;

  esp_now_send(gatewayMac, (uint8_t*)&statusMsg, sizeof(statusMsg));
  Serial.printf("[TX->GW] CarAtGate: %d | Barrier: %s\n",
                statusMsg.car_at_gate, isGateOpen ? "OPEN" : "CLOSED");
}

void setBarrier(bool open) {
  if (isGateOpen == open) return;
  isGateOpen = open;
  barrierServo.write(open ? ANGLE_OPEN : ANGLE_CLOSED);

  if (open) {
    carPassedThrough = false;
    carLeftTimer = 0;
  }

  Serial.printf("[BARRIER] %s\n", open ? "MO (OPEN)" : "DONG (CLOSED)");
  updateOLED();
  sendGateStatus();
}

// ==========================================
// 5. ĐO SIÊU ÂM LỌC TRUNG VỊ 3 MẪU
// ==========================================
float readSingleDistCm() {
  digitalWrite(TRIG_PIN, LOW);
  delayMicroseconds(2);
  digitalWrite(TRIG_PIN, HIGH);
  delayMicroseconds(10);
  digitalWrite(TRIG_PIN, LOW);

  long duration = pulseIn(ECHO_PIN, HIGH, 20000);
  if (duration == 0) return 999.0;
  return duration * 0.0343 / 2.0;
}

bool checkCarAtGate() {
  float d1 = readSingleDistCm();
  delay(10);
  float d2 = readSingleDistCm();
  delay(10);
  float d3 = readSingleDistCm();

  float med;
  if ((d1 <= d2 && d2 <= d3) || (d3 <= d2 && d2 <= d1)) med = d2;
  else if ((d2 <= d1 && d1 <= d3) || (d3 <= d1 && d1 <= d2)) med = d1;
  else med = d3;

  return (med > 1.5 && med < CAR_GATE_CM);
}

// ==========================================
// 6. DÒ KÊNH WI-FI & CALLBACK ESP-NOW
// ==========================================
int32_t getWiFiChannel(const char* ssid) {
  int32_t n = WiFi.scanNetworks();
  for (int32_t i = 0; i < n; i++) {
    if (strcmp(ssid, WiFi.SSID(i).c_str()) == 0) return WiFi.channel(i);
  }
  return 1;
}

void OnDataRecv(const esp_now_recv_info_t* info, const uint8_t* incomingData, int len) {
  if (len == sizeof(struct_gate_downlink) && downlinkQueue != NULL) {
    struct_gate_downlink msg;
    memcpy(&msg, incomingData, sizeof(msg));
    xQueueSend(downlinkQueue, &msg, 0);
  }
}

void OnDataSent(const wifi_tx_info_t* tx_info, esp_now_send_status_t status) {
  Serial.printf("[ESP-NOW ACK] %s\n", status == ESP_NOW_SEND_SUCCESS ? "SUCCESS" : "FAIL");
}

// ==========================================
// 7. SETUP & LOOP
// ==========================================
void setup() {
  Serial.begin(115200);
  pinMode(TRIG_PIN, OUTPUT);
  pinMode(ECHO_PIN, INPUT);

  // Khởi tạo OLED
  Wire.begin(21, 22);
  if (!display.begin(SSD1306_SWITCHCAPVCC, 0x3C)) {
    Serial.println("[OLED] Khong tim thay man hinh 0x3C!");
  }
  updateOLED();

  // Khởi tạo Servo (mặc định đóng barrier)
  barrierServo.setPeriodHertz(50);
  barrierServo.attach(SERVO_PIN, 500, 2400);
  barrierServo.write(ANGLE_CLOSED);

  downlinkQueue = xQueueCreate(10, sizeof(struct_gate_downlink));

  // Cấu hình Wi-Fi STA và đồng bộ kênh với Gateway
  WiFi.mode(WIFI_STA);
  Serial.printf("\n[GATE NODE] STA MAC: %s\n", WiFi.macAddress().c_str());

  int32_t channel = getWiFiChannel(WIFI_SSID);
  esp_wifi_set_channel(channel, WIFI_SECOND_CHAN_NONE);
  Serial.printf("[GATE NODE] Channel: %d\n", channel);

  if (esp_now_init() != ESP_OK) ESP.restart();
  esp_now_register_recv_cb(OnDataRecv);
  esp_now_register_send_cb(OnDataSent);

  esp_now_peer_info_t peerInfo = {};
  memcpy(peerInfo.peer_addr, gatewayMac, 6);
  peerInfo.channel = 0;
  peerInfo.ifidx   = WIFI_IF_STA;
  peerInfo.encrypt = false;
  esp_now_add_peer(&peerInfo);

  delay(300);
  sendGateStatus();
}

void loop() {
  unsigned long now = millis();

  // 1. Xử lý lệnh nhận từ Gateway (Mở/Đóng barrier hoặc cập nhật OLED)
  struct_gate_downlink msg;
  while (xQueueReceive(downlinkQueue, &msg, 0) == pdTRUE) {
    if (msg.cmd_type == 1) {
      setBarrier(msg.gate_action == 1);
    } else if (msg.cmd_type == 2) {
      currentFreeSlots = msg.free_slots;
      strncpy(currentOledText, msg.oled_text, sizeof(currentOledText) - 1);
      currentOledText[sizeof(currentOledText) - 1] = '\0';
      Serial.printf("[OLED] Cap nhat: %d cho (%s)\n", currentFreeSlots, currentOledText);
      updateOLED();
    }
  }

  // 2. Kiểm tra cảm biến siêu âm tại cổng
  bool currentCar = checkCarAtGate();
  if (currentCar != carAtGate) {
    carAtGate = currentCar;
    updateOLED();
    sendGateStatus();

    if (isGateOpen && !carAtGate) {
      // Xe đã bắt đầu rời khỏi vùng cảm biến cổng
      carPassedThrough = true;
      carLeftTimer = now;
    }
  }

  // 3. Tự động đóng barrier sau 2.5s kể từ lúc xe đi qua khỏi cảm biến cổng
  if (isGateOpen && carPassedThrough && !carAtGate && (now - carLeftTimer >= AUTO_CLOSE_DELAY_MS)) {
    carPassedThrough = false;
    setBarrier(false);
  }

  delay(50);
}