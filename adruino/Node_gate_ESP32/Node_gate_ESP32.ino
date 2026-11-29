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
const char* WIFI_SSID   = "P701";
uint8_t gatewayMac[]    = {0x30, 0x76, 0xF5, 0xA9, 0xFD, 0x90}; // STA MAC (:90) của Gateway

// ==========================================
// 2. CHÂN PHẦN CỨNG & THAM SỐ
// ==========================================
#define TRIG_PIN        5
#define ECHO_PIN        18
#define SERVO_IN_PIN    19    // Servo cổng vào (IN)
#define SERVO_OUT_PIN   23    // Servo cổng ra (OUT)
#define SCREEN_WIDTH    128
#define SCREEN_HEIGHT   64

const float CAR_GATE_CM              = 7.0;  // Ngưỡng phát hiện xe đứng trước cổng IN
const int   ANGLE_CLOSED             = 0;    // Góc Servo khi đóng barrier
const int   ANGLE_OPEN               = 90;   // Góc Servo khi mở barrier
const unsigned long IN_AUTO_CLOSE_MS  = 2500; // Cổng IN: xe qua khỏi cảm biến 2.5s thì tự đóng

Adafruit_SSD1306 display(SCREEN_WIDTH, SCREEN_HEIGHT, &Wire, -1);
Servo servoIn;
Servo servoOut;

// ==========================================
// 3. CẤU TRÚC GÓI TIN ESP-NOW (KHỚP 100% GATEWAY)
// ==========================================
typedef struct {
  uint8_t car_at_gate;   // 0 = Không có xe ở cổng IN, 1 = Có xe ở cổng IN
  uint8_t in_state;      // Cổng IN:  0 = CLOSED, 1 = OPEN
  uint8_t out_state;     // Cổng OUT: 0 = CLOSED, 1 = OPEN
} struct_gate_status;

typedef struct {
  uint8_t cmd_type;      // 1 = Điều khiển barrier, 2 = Cập nhật OLED
  uint8_t gate_id;       // 1 = Cổng IN, 2 = Cổng OUT
  uint8_t gate_action;   // 1 = OPEN, 0 = CLOSE
  uint8_t free_slots;    // Tổng chỗ trống
  char oled_text[31];    // Chuỗi vị trí trống (VD: "F1: S1,S2 | F2: S1")
} struct_gate_downlink;

QueueHandle_t downlinkQueue;

// Trạng thái cổng IN
bool carAtGate        = false;
bool isInOpen         = false;
bool carPassedThrough = false;
unsigned long carLeftTimer = 0;
int stableInCount     = 0;
bool lastRawIn        = false;

// Trạng thái cổng OUT (Đóng/Mở hoàn toàn theo lệnh Server)
bool isOutOpen        = false;

// Dữ liệu hiển thị OLED
uint8_t currentFreeSlots = 4;
char currentOledText[31] = "F1: S1,S2 | F2: S1,S2";

// ==========================================
// 4. HIỂN THỊ OLED & ĐIỀU KHIỂN 2 BARRIER
// ==========================================
void updateOLED() {
  display.clearDisplay();
  display.setTextColor(SSD1306_WHITE);

  // 1. Tiêu đề giữ nguyên
  display.setTextSize(1);
  display.setCursor(16, 0);
  display.println("SMART PARKING IOT");
  display.drawLine(0, 10, 128, 10, SSD1306_WHITE);

  // 2. Chữ Available giữ nguyên, phần số 4/4 phóng to cỡ 2
  display.setTextSize(1);
  display.setCursor(0, 18);
  display.print("Available:");

  display.setTextSize(2);
  display.setCursor(68, 14);
  display.printf("%d/4", currentFreeSlots);

  // 3. Danh sách vị trí trống giữ nguyên
  display.setTextSize(1);
  display.setCursor(0, 34);
  if (currentFreeSlots == 0) {
    display.println("PARKING FULL!");
  } else {
    display.println(currentOledText);
  }

  // 4. Dòng dưới cùng: Bỏ trạng thái Gate, chỉ giữ Car để kiểm tra cảm biến siêu âm
  display.drawLine(0, 50, 128, 50, SSD1306_WHITE);
  display.setCursor(0, 54);
  display.printf("Car IN: %s", carAtGate ? "YES" : "NO");

  display.display();
}

void sendGateStatus() {
  struct_gate_status statusMsg;
  statusMsg.car_at_gate = carAtGate ? 1 : 0;
  statusMsg.in_state    = isInOpen ? 1 : 0;
  statusMsg.out_state   = isOutOpen ? 1 : 0;

  esp_now_send(gatewayMac, (uint8_t*)&statusMsg, sizeof(statusMsg));
  Serial.printf("[TX->GW] CarAtIn: %d | IN: %s | OUT: %s\n",
                statusMsg.car_at_gate,
                isInOpen ? "OPEN" : "CLOSED",
                isOutOpen ? "OPEN" : "CLOSED");
}

void setBarrierIn(bool open) {
  if (isInOpen == open) return;
  isInOpen = open;
  servoIn.write(open ? ANGLE_OPEN : ANGLE_CLOSED);

  if (open) {
    carPassedThrough = false;
    carLeftTimer = 0;
  }

  Serial.printf("[BARRIER IN] %s\n", open ? "MO (OPEN)" : "DONG (CLOSED)");
  sendGateStatus();
}

void setBarrierOut(bool open) {
  if (isOutOpen == open) return;
  isOutOpen = open;
  servoOut.write(open ? ANGLE_OPEN : ANGLE_CLOSED);

  Serial.printf("[BARRIER OUT] %s\n", open ? "MO (OPEN)" : "DONG (CLOSED)");
  sendGateStatus();
}

// ==========================================
// 5. ĐO SIÊU ÂM LỌC TRUNG VỊ 3 MẪU (CỔNG IN)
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

  // Khởi tạo 2 Servo (mặc định đóng cả 2 barrier)
  servoIn.setPeriodHertz(50);
  servoIn.attach(SERVO_IN_PIN, 500, 2400);
  servoIn.write(ANGLE_CLOSED);

  servoOut.setPeriodHertz(50);
  servoOut.attach(SERVO_OUT_PIN, 500, 2400);
  servoOut.write(ANGLE_CLOSED);

  downlinkQueue = xQueueCreate(10, sizeof(struct_gate_downlink));

  // Cấu hình Wi-Fi STA và đồng bộ kênh với Gateway
  WiFi.mode(WIFI_STA);
  delay(100);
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

  // 1. Xử lý lệnh nhận từ Gateway (Mở/Đóng barrier IN/OUT hoặc cập nhật OLED)
  struct_gate_downlink msg;
  while (xQueueReceive(downlinkQueue, &msg, 0) == pdTRUE) {
    if (msg.cmd_type == 1) {
      if (msg.gate_id == 1) {
        setBarrierIn(msg.gate_action == 1);
      } else if (msg.gate_id == 2) {
        setBarrierOut(msg.gate_action == 1);
      }
    } else if (msg.cmd_type == 2) {
      currentFreeSlots = msg.free_slots;
      strncpy(currentOledText, msg.oled_text, sizeof(currentOledText) - 1);
      currentOledText[sizeof(currentOledText) - 1] = '\0';
      Serial.printf("[OLED] Cap nhat: %d cho (%s)\n", currentFreeSlots, currentOledText);
      updateOLED();
    }
  }

  // 2. Kiểm tra cảm biến siêu âm tại cổng IN (lọc ổn định 3 mẫu)
  bool rawIn = checkCarAtGate();
  if (rawIn == lastRawIn) {
    if (++stableInCount >= 3 && rawIn != carAtGate) {
      carAtGate = rawIn;
      updateOLED();
      sendGateStatus();

      if (isInOpen && !carAtGate) {
        carPassedThrough = true;
        carLeftTimer = now;
      }
    }
  } else {
    stableInCount = 0;
    lastRawIn = rawIn;
  }

  // 3. Tự động đóng barrier IN sau 2.5s kể từ lúc xe đi qua khỏi cảm biến cổng IN
  if (isInOpen && carPassedThrough && !carAtGate && (now - carLeftTimer >= IN_AUTO_CLOSE_MS)) {
    carPassedThrough = false;
    setBarrierIn(false);
  }

  delay(50);
}