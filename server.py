# import json
# import threading
# import time
# import paho.mqtt.client as mqtt

# # ==========================================
# # 1. CẤU HÌNH KẾT NỐI MQTT BROKER
# # ==========================================
# BROKER_IP = "192.168.223.51"
# BROKER_PORT = 1883

# TOPIC_SLOTS_STATUS  = "parking/slots/status"
# TOPIC_SLOTS_RESERVE = "parking/slots/reserve"
# TOPIC_GATE_STATUS   = "parking/gate/status"
# TOPIC_GATE_CMD      = "parking/gate/cmd"
# TOPIC_GATE_OLED     = "parking/gate/oled"
# TOPIC_APP_BOOK      = "parking/app/book"     # Topic tùy chọn để Web/App gửi lệnh đặt chỗ

# # ==========================================
# # 2. TRẠNG THÁI HỆ THỐNG (STATE MANAGEMENT)
# # ==========================================
# state_lock = threading.Lock()

# slots = {
#     "F1_S1": {"node_id": 1, "slot_index": 0, "occupied": False, "reserved": False},
#     "F1_S2": {"node_id": 1, "slot_index": 1, "occupied": False, "reserved": False},
#     "F2_S1": {"node_id": 2, "slot_index": 0, "occupied": False, "reserved": False},
#     "F2_S2": {"node_id": 2, "slot_index": 1, "occupied": False, "reserved": False},
# }

# gate_state = {
#     "car_at_gate": False,
#     "barrier": "CLOSED",
#     "pending_walkin_cars": 0,  # Số xe vãng lai đã qua cổng nhưng chưa vào ô đỗ
#     "next_entry_mode": "walkin",  # "walkin" (vãng lai) | "reserved" (đặt trước) | "exit" (xe ra)
# }


# # ==========================================
# # 3. CÁC HÀM TÍNH TOÁN & GỬI LỆNH XUỐNG GATEWAY
# # ==========================================
# def build_oled_payload():
#     """Tính tổng chỗ trống và danh sách vị trí hiển thị lên OLED."""
#     f1_free = []
#     f2_free = []
#     unclaimed_slots = 0

#     for code, info in slots.items():
#         if not info["occupied"] and not info["reserved"]:
#             unclaimed_slots += 1
#             if info["node_id"] == 1:
#                 f1_free.append(f"S{info['slot_index'] + 1}")
#             elif info["node_id"] == 2:
#                 f2_free.append(f"S{info['slot_index'] + 1}")

#     # Trừ thêm số xe vãng lai vừa qua cổng nhưng chưa vào chuồng
#     free_slots = max(0, unclaimed_slots - gate_state["pending_walkin_cars"])

#     if free_slots == 0:
#         text = "PARKING FULL!"
#     else:
#         f1_str = ",".join(f1_free) if f1_free else "-"
#         f2_str = ",".join(f2_free) if f2_free else "-"
#         text = f"F1:{f1_str} | F2:{f2_str}"

#     return {"free_slots": free_slots, "text": text[:30]}


# def publish_oled(client):
#     payload = build_oled_payload()
#     client.publish(TOPIC_GATE_OLED, json.dumps(payload), qos=1)
#     print(f"[OLED -> GW] Slots: {payload['free_slots']}/4 | Text: '{payload['text']}'")


# def publish_gate_cmd(client, action):
#     payload = {"action": action}
#     client.publish(TOPIC_GATE_CMD, json.dumps(payload), qos=1)
#     print(f"[GATE -> GW] Action: {action}")


# def publish_slot_reserve(client, node_id, slot_index, is_reserved):
#     payload = {
#         "node_id": node_id,
#         "slot_index": slot_index,
#         "is_reserved": 1 if is_reserved else 0,
#     }
#     client.publish(TOPIC_SLOTS_RESERVE, json.dumps(payload), qos=1)
#     print(f"[LED  -> GW] Node {node_id} Slot {slot_index} -> Reserved={is_reserved}")


# # ==========================================
# # 4. NGHIỆP VỤ ĐẶT CHỖ & XỬ LÝ SỰ KIỆN
# # ==========================================
# def book_slot(client, slot_code, is_reserved=True):
#     """Đặt trước hoặc hủy đặt trước một ô đỗ."""
#     with state_lock:
#         if slot_code not in slots:
#             print(f"[ERR] Ma o '{slot_code}' khong ton tai!")
#             return False

#         slot = slots[slot_code]
#         if is_reserved:
#             if slot["occupied"] or slot["reserved"]:
#                 print(f"[WARN] O {slot_code} da co xe hoac da duoc dat truoc!")
#                 return False
#             # Kiểm tra bãi còn chỗ khả dụng cho khách đặt trước không
#             current_free = build_oled_payload()["free_slots"]
#             if current_free <= 0:
#                 print("[WARN] Bai da het cho kha dung de dat truoc!")
#                 return False

#         slot["reserved"] = is_reserved
#         publish_slot_reserve(client, slot["node_id"], slot["slot_index"], is_reserved)
#         publish_oled(client)
#         return True



# # def handle_car_at_gate(client, car_present):
# #     """Xử lý khi cảm biến siêu âm tại cổng phát hiện xe."""
# #     with state_lock:
# #         was_present = gate_state["car_at_gate"]
# #         gate_state["car_at_gate"] = car_present

# #         # Chỉ kích hoạt khi xe vừa mới tiến tới cổng (cạnh lên 0 -> 1)
# #         if car_present and not was_present:
# #             mode = gate_state["next_entry_mode"]
# #             print(f"\n[EVENT] Co xe tai cong! Che do xac thuc hien tai: [{mode.upper()}]")

# #             if mode == "exit":
# #                 print("[LOGIC] Xe trong bai di ra -> Mo barrier.")
# #                 publish_gate_cmd(client, "OPEN")
# #                 # Reset về mặc định khách vãng lai cho lượt xe tới tiếp theo
# #                 gate_state["next_entry_mode"] = "walkin"

# #             elif mode == "reserved":
# #                 has_reserved = any(s["reserved"] and not s["occupied"] for s in slots.values())
# #                 if not has_reserved:
# #                     print("[WARN] Khong tim thay o dat truoc nao hop le! Tu choi mo cong.")
# #                     return
# #                 print("[LOGIC] Khach DAT TRUOC hop le -> Mo barrier (Giu nguyen OLED).")
# #                 publish_gate_cmd(client, "OPEN")
# #                 gate_state["next_entry_mode"] = "walkin"

# #             else:  # mode == "walkin"
# #                 current_free = build_oled_payload()["free_slots"]
# #                 if current_free <= 0:
# #                     print("[LOGIC] Bai DA DAY -> Tu choi mo barrier cho khach vang lai!")
# #                     return
# #                 gate_state["pending_walkin_cars"] += 1
# #                 print(
# #                     f"[LOGIC] Khach VANG LAI -> Mo barrier & tru truoc 1 suat tong "
# #                     f"(Dang cho vao chuong: {gate_state['pending_walkin_cars']})."
# #                 )
# #                 publish_gate_cmd(client, "OPEN")
# #                 publish_oled(client)

# def process_gate_pass(client, mode):
#     """Xử lý mở cổng sau khi khách quét mã (hoặc xác nhận xe ra)."""
#     with state_lock:
#         if not gate_state["car_at_gate"]:
#             print("[WARN] Hien tai KHONG CO XE dung truoc cong!")
#             return

#         if mode == "exit":
#             print("[LOGIC] Xac nhan XE RA -> Mo barrier.")
#             publish_gate_cmd(client, "OPEN")

#         elif mode == "reserved":
#             has_reserved = any(s["reserved"] and not s["occupied"] for s in slots.values())
#             if not has_reserved:
#                 print("[WARN] Khong co o dat truoc nao hop le! Tu choi mo cong.")
#                 return
#             print("[LOGIC] Xac nhan KHACH DAT TRUOC -> Mo barrier (Giu nguyen OLED).")
#             publish_gate_cmd(client, "OPEN")

#         elif mode == "walkin":
#             current_free = build_oled_payload()["free_slots"]
#             if current_free <= 0:
#                 print("[LOGIC] Bai DA DAY -> Tu choi mo barrier!")
#                 return
#             gate_state["pending_walkin_cars"] += 1
#             print(
#                 f"[LOGIC] Xac nhan KHACH VANG LAI -> Mo barrier & tru 1 suat tong "
#                 f"(Dang tim chuong: {gate_state['pending_walkin_cars']})."
#             )
#             publish_gate_cmd(client, "OPEN")
#             publish_oled(client)


# def handle_car_at_gate(client, car_present):
#     """Chỉ thông báo khi có xe tới cổng và chờ lệnh quét mã."""
#     with state_lock:
#         was_present = gate_state["car_at_gate"]
#         gate_state["car_at_gate"] = car_present

#         if car_present and not was_present:
#             print("\n[EVENT] Co xe dung truoc cong! Go 'walkin', 'reserved' hoac 'exit' de mo barrier.")
#         elif not car_present and was_present:
#             print("\n[EVENT] Xe da roi khoi vung cam bien cong.")


# def handle_slot_status(client, data):
#     """Xử lý cập nhật cảm biến từ 2 Node tầng."""
#     slot_code = data.get("slot_code")
#     is_occupied = bool(data.get("is_occupied", 0))

#     with state_lock:
#         if slot_code not in slots:
#             return

#         slot = slots[slot_code]
#         prev_occupied = slot["occupied"]
#         if prev_occupied == is_occupied:
#             return

#         slot["occupied"] = is_occupied

#         if is_occupied:
#             # Xe vừa đỗ vào ô
#             if slot["reserved"]:
#                 print(f"[EVENT] Xe dat truoc da vao dung o {slot_code}.")
#                 slot["reserved"] = False
#             else:
#                 if gate_state["pending_walkin_cars"] > 0:
#                     gate_state["pending_walkin_cars"] -= 1
#                 print(
#                     f"[EVENT] Xe vang lai da do vao o {slot_code} "
#                     f"(Con lai dang tim cho: {gate_state['pending_walkin_cars']})."
#                 )
#         else:
#             # Xe vừa rời khỏi ô
#             slot["reserved"] = False
#             publish_slot_reserve(client, slot["node_id"], slot["slot_index"], False)
#             print(f"[EVENT] Xe da roi khoi o {slot_code}.")

#         publish_oled(client)


# # ==========================================
# # 5. CALLBACK MQTT
# # ==========================================
# def on_connect(client, userdata, flags, reason_code, properties=None):
#     print(f"[MQTT] Connected to {BROKER_IP}:{BROKER_PORT} (rc={reason_code})")
#     client.subscribe([
#         (TOPIC_SLOTS_STATUS, 1),
#         (TOPIC_GATE_STATUS, 1),
#         (TOPIC_APP_BOOK, 1),
#     ])
#     with state_lock:
#         publish_oled(client)


# def on_message(client, userdata, msg):
#     topic = msg.topic
#     try:
#         payload = json.loads(msg.payload.decode("utf-8"))
#     except json.JSONDecodeError:
#         print(f"[ERR] JSON khong hop le tu {topic}: {msg.payload}")
#         return

#     if topic == TOPIC_SLOTS_STATUS:
#         handle_slot_status(client, payload)

#     elif topic == TOPIC_GATE_STATUS:
#         gate_state["barrier"] = payload.get("gate_state", gate_state["barrier"])
#         if "car_at_gate" in payload:
#             handle_car_at_gate(client, bool(payload["car_at_gate"]))

#     elif topic == TOPIC_APP_BOOK:
#         # Cho phép đặt chỗ từ bên ngoài qua MQTT: {"slot_code": "F1_S1", "is_reserved": 1}
#         slot_code = payload.get("slot_code")
#         is_res = bool(payload.get("is_reserved", 1))
#         book_slot(client, slot_code, is_res)


# # ==========================================
# # 6. GIAO DIỆN DÒNG LỆNH GIẢ LẬP QUÉT MÃ / APP
# # ==========================================
# def console_cli(client):
#     print("\n" + "=" * 55)
#     print(" BANG DIEU KHIEN SERVER BAI DO XE THONG MINH")
#     print("=" * 55)
#     print("  book <F1_S1|F1_S2|F2_S1|F2_S2>   : Dat truoc o do (Bat LED + Tru OLED)")
#     print("  unbook <F1_S1|F1_S2|F2_S1|F2_S2> : Huy dat truoc o do")
#     print("  mode reserved                    : Xe tiep theo o cong la KHACH DAT TRUOC")
#     print("  mode walkin                      : Xe tiep theo o cong la KHACH VANG LAI (Mac dinh)")
#     print("  mode exit                        : Mo cong cho XE TRONG BAI DI RA")
#     print("  open / close                     : Dieu khien thu cong barrier")
#     print("  status                           : Xem trang thai toan he thong")
#     print("  quit                             : Thoat chuong trinh")
#     print("=" * 55 + "\n")

#     while True:
#         try:
#             cmd = input("server> ").strip().lower()
#         except (EOFError, KeyboardInterrupt):
#             break

#         if not cmd:
#             continue

#         parts = cmd.split()
#         if parts[0] == "book" and len(parts) == 2:
#             book_slot(client, parts[1].upper(), True)

#         elif parts[0] == "unbook" and len(parts) == 2:
#             book_slot(client, parts[1].upper(), False)

#         elif parts[0] == "mode" and len(parts) == 2 and parts[1] in ("walkin", "reserved", "exit"):
#             with state_lock:
#                 gate_state["next_entry_mode"] = parts[1]
#             print(f"[MODE] Da chuyen che do don xe tai cong sang: {parts[1].upper()}")

#         elif parts[0] == "open":
#             publish_gate_cmd(client, "OPEN")

#         elif parts[0] == "close":
#             publish_gate_cmd(client, "CLOSE")

#         elif parts[0] == "status":
#             with state_lock:
#                 oled = build_oled_payload()
#                 print(f"--- TRANG THAI HE THONG ---")
#                 print(f"OLED: {oled['free_slots']}/4 | '{oled['text']}'")
#                 print(
#                     f"Cong: Barrier={gate_state['barrier']} | CarAtGate={gate_state['car_at_gate']} | "
#                     f"Mode={gate_state['next_entry_mode']} | PendingWalkin={gate_state['pending_walkin_cars']}"
#                 )
#                 for k, v in slots.items():
#                     print(f"  {k}: Occupied={v['occupied']} | Reserved={v['reserved']}")

#         elif parts[0] == "quit":
#             break
#         else:
#             print("[?] Lenh khong hop le. Go 'status' hoac xem huong dan phia tren.")


# def main():
#     client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="Python_Parking_Server")
#     client.on_connect = on_connect
#     client.on_message = on_message

#     client.connect(BROKER_IP, BROKER_PORT, keepalive=60)
#     client.loop_start()

#     time.sleep(0.5)
#     console_cli(client)

#     client.loop_stop()
#     client.disconnect()


# if __name__ == "__main__":
#     main()


import json
import threading
import time
import paho.mqtt.client as mqtt

# ==========================================
# 1. CẤU HÌNH KẾT NỐI MQTT BROKER
# ==========================================
BROKER_IP = "127.0.0.1"  # Chạy chung máy với Mosquitto (IP LAN: 192.168.0.198)
BROKER_PORT = 1883

TOPIC_SLOTS_STATUS  = "parking/slots/status"
TOPIC_SLOTS_RESERVE = "parking/slots/reserve"
TOPIC_GATE_STATUS   = "parking/gate/status"
TOPIC_GATE_CMD      = "parking/gate/cmd"
TOPIC_GATE_OLED     = "parking/gate/oled"
TOPIC_APP_BOOK      = "parking/app/book"

# ==========================================
# 2. TRẠNG THÁI HỆ THỐNG (STATE MANAGEMENT)
# ==========================================
state_lock = threading.Lock()

slots = {
    "F1_S1": {"node_id": 1, "slot_index": 0, "occupied": False, "reserved": False},
    "F1_S2": {"node_id": 1, "slot_index": 1, "occupied": False, "reserved": False},
    "F2_S1": {"node_id": 2, "slot_index": 0, "occupied": False, "reserved": False},
    "F2_S2": {"node_id": 2, "slot_index": 1, "occupied": False, "reserved": False},
}

gate_state = {
    "car_at_gate": False,
    "barrier": "CLOSED",
    "pending_walkin_cars": 0,
}


# ==========================================
# 3. CÁC HÀM TÍNH TOÁN & GỬI LỆNH XUỐNG GATEWAY
# ==========================================
def build_oled_payload():
    """Tính tổng chỗ trống và danh sách vị trí hiển thị lên OLED."""
    f1_free = []
    f2_free = []
    unclaimed_slots = 0

    for code, info in slots.items():
        if not info["occupied"] and not info["reserved"]:
            unclaimed_slots += 1
            if info["node_id"] == 1:
                f1_free.append(f"S{info['slot_index'] + 1}")
            elif info["node_id"] == 2:
                f2_free.append(f"S{info['slot_index'] + 1}")

    free_slots = max(0, unclaimed_slots - gate_state["pending_walkin_cars"])

    if free_slots == 0:
        text = "PARKING FULL!"
    else:
        f1_str = ",".join(f1_free) if f1_free else "-"
        f2_str = ",".join(f2_free) if f2_free else "-"
        text = f"F1:{f1_str} | F2:{f2_str}"

    return {"free_slots": free_slots, "text": text[:30]}


def publish_oled(client):
    payload = build_oled_payload()
    client.publish(TOPIC_GATE_OLED, json.dumps(payload), qos=1)
    print(f"[OLED -> GW] Slots: {payload['free_slots']}/4 | Text: '{payload['text']}'")


def publish_gate_cmd(client, action):
    payload = {"action": action}
    client.publish(TOPIC_GATE_CMD, json.dumps(payload), qos=1)
    print(f"[GATE -> GW] Action: {action}")


def publish_slot_reserve(client, node_id, slot_index, is_reserved):
    payload = {
        "node_id": node_id,
        "slot_index": slot_index,
        "is_reserved": 1 if is_reserved else 0,
    }
    client.publish(TOPIC_SLOTS_RESERVE, json.dumps(payload), qos=1)
    print(f"[LED  -> GW] Node {node_id} Slot {slot_index} -> Reserved={is_reserved}")


# ==========================================
# 4. NGHIỆP VỤ ĐẶT CHỖ & XỬ LÝ SỰ KIỆN
# ==========================================
def book_slot(client, slot_code, is_reserved=True):
    """Đặt trước hoặc hủy đặt trước một ô đỗ."""
    with state_lock:
        if slot_code not in slots:
            print(f"[ERR] Ma o '{slot_code}' khong ton tai!")
            return False

        slot = slots[slot_code]
        if is_reserved:
            if slot["occupied"] or slot["reserved"]:
                print(f"[WARN] O {slot_code} da co xe hoac da duoc dat truoc!")
                return False
            current_free = build_oled_payload()["free_slots"]
            if current_free <= 0:
                print("[WARN] Bai da het cho kha dung de dat truoc!")
                return False

        slot["reserved"] = is_reserved
        publish_slot_reserve(client, slot["node_id"], slot["slot_index"], is_reserved)
        publish_oled(client)
        return True


def process_gate_pass(client, mode):
    """Xử lý mở cổng sau khi khách quét mã (hoặc xác nhận xe ra)."""
    with state_lock:
        if not gate_state["car_at_gate"]:
            print("[WARN] Hien tai KHONG CO XE dung truoc cong!")
            return

        if mode == "exit":
            print("[LOGIC] Xac nhan XE RA -> Mo barrier.")
            publish_gate_cmd(client, "OPEN")

        elif mode == "reserved":
            has_reserved = any(s["reserved"] and not s["occupied"] for s in slots.values())
            if not has_reserved:
                print("[WARN] Khong co o dat truoc nao hop le! Tu choi mo cong.")
                return
            print("[LOGIC] Xac nhan KHACH DAT TRUOC -> Mo barrier (Giu nguyen OLED).")
            publish_gate_cmd(client, "OPEN")

        elif mode == "walkin":
            current_free = build_oled_payload()["free_slots"]
            if current_free <= 0:
                print("[LOGIC] Bai DA DAY -> Tu choi mo barrier!")
                return
            gate_state["pending_walkin_cars"] += 1
            print(
                f"[LOGIC] Xac nhan KHACH VANG LAI -> Mo barrier & tru 1 suat tong "
                f"(Dang tim chuong: {gate_state['pending_walkin_cars']})."
            )
            publish_gate_cmd(client, "OPEN")
            publish_oled(client)


def handle_car_at_gate(client, car_present):
    """Chỉ thông báo khi có xe tới cổng và chờ lệnh quét mã."""
    with state_lock:
        was_present = gate_state["car_at_gate"]
        gate_state["car_at_gate"] = car_present

        if car_present and not was_present:
            print("\n[EVENT] Co xe dung truoc cong! Go 'walkin', 'reserved' hoac 'exit' de mo barrier.")
        elif not car_present and was_present:
            print("\n[EVENT] Xe da roi khoi vung cam bien cong.")


def handle_slot_status(client, data):
    """Xử lý cập nhật cảm biến từ 2 Node tầng."""
    slot_code = data.get("slot_code")
    is_occupied = bool(data.get("is_occupied", 0))

    with state_lock:
        if slot_code not in slots:
            return

        slot = slots[slot_code]
        prev_occupied = slot["occupied"]
        if prev_occupied == is_occupied:
            return

        slot["occupied"] = is_occupied

        if is_occupied:
            if slot["reserved"]:
                print(f"[EVENT] Xe dat truoc da vao dung o {slot_code}.")
                slot["reserved"] = False
            else:
                if gate_state["pending_walkin_cars"] > 0:
                    gate_state["pending_walkin_cars"] -= 1
                print(
                    f"[EVENT] Xe vang lai da do vao o {slot_code} "
                    f"(Con lai dang tim cho: {gate_state['pending_walkin_cars']})."
                )
        else:
            slot["reserved"] = False
            publish_slot_reserve(client, slot["node_id"], slot["slot_index"], False)
            print(f"[EVENT] Xe da roi khoi o {slot_code}.")

        publish_oled(client)


# ==========================================
# 5. CALLBACK MQTT
# ==========================================
def on_connect(client, userdata, flags, reason_code, properties=None):
    print(f"[MQTT] Connected to {BROKER_IP}:{BROKER_PORT} (rc={reason_code})")
    client.subscribe([
        (TOPIC_SLOTS_STATUS, 1),
        (TOPIC_GATE_STATUS, 1),
        (TOPIC_APP_BOOK, 1),
    ])
    with state_lock:
        publish_oled(client)


def on_message(client, userdata, msg):
    topic = msg.topic
    try:
        payload = json.loads(msg.payload.decode("utf-8"))
    except json.JSONDecodeError:
        print(f"[ERR] JSON khong hop le tu {topic}: {msg.payload}")
        return

    if topic == TOPIC_SLOTS_STATUS:
        handle_slot_status(client, payload)

    elif topic == TOPIC_GATE_STATUS:
        gate_state["barrier"] = payload.get("gate_state", gate_state["barrier"])
        if "car_at_gate" in payload:
            handle_car_at_gate(client, bool(payload["car_at_gate"]))

    elif topic == TOPIC_APP_BOOK:
        slot_code = payload.get("slot_code")
        is_res = bool(payload.get("is_reserved", 1))
        book_slot(client, slot_code, is_res)


# ==========================================
# 6. GIAO DIỆN DÒNG LỆNH GIẢ LẬP QUÉT MÃ / APP
# ==========================================
def console_cli(client):
    print("\n" + "=" * 55)
    print(" BANG DIEU KHIEN SERVER BAI DO XE THONG MINH")
    print("=" * 55)
    print("  book <F1_S1|F1_S2|F2_S1|F2_S2>   : Dat truoc o do (Bat LED + Tru OLED)")
    print("  unbook <F1_S1|F1_S2|F2_S1|F2_S2> : Huy dat truoc o do")
    print("  walkin                           : Xac nhan xe o cong la KHACH VANG LAI")
    print("  reserved                         : Xac nhan xe o cong la KHACH DAT TRUOC")
    print("  exit                             : Xac nhan mo cong cho XE DI RA")
    print("  open / close                     : Dieu khien thu cong barrier")
    print("  reset                            : Xoa trang thai ve mac dinh (4/4)")
    print("  status                           : Xem trang thai toan he thong")
    print("  quit                             : Thoat chuong trinh")
    print("=" * 55 + "\n")

    while True:
        try:
            cmd = input("server> ").strip().lower()
        except (EOFError, KeyboardInterrupt):
            break

        if not cmd:
            continue

        parts = cmd.split()
        if parts[0] == "book" and len(parts) == 2:
            book_slot(client, parts[1].upper(), True)

        elif parts[0] == "unbook" and len(parts) == 2:
            book_slot(client, parts[1].upper(), False)

        elif parts[0] in ("walkin", "reserved", "exit"):
            process_gate_pass(client, parts[0])

        elif parts[0] == "open":
            publish_gate_cmd(client, "OPEN")

        elif parts[0] == "close":
            publish_gate_cmd(client, "CLOSE")

        elif parts[0] == "reset":
            with state_lock:
                gate_state["pending_walkin_cars"] = 0
                for s in slots.values():
                    s["reserved"] = False
                    publish_slot_reserve(client, s["node_id"], s["slot_index"], False)
                publish_oled(client)
            print("[RESET] Da dua he thong ve trang thai ban dau.")

        elif parts[0] == "status":
            with state_lock:
                oled = build_oled_payload()
                print("--- TRANG THAI HE THONG ---")
                print(f"OLED: {oled['free_slots']}/4 | '{oled['text']}'")
                print(
                    f"Cong: Barrier={gate_state['barrier']} | CarAtGate={gate_state['car_at_gate']} | "
                    f"PendingWalkin={gate_state['pending_walkin_cars']}"
                )
                for k, v in slots.items():
                    print(f"  {k}: Occupied={v['occupied']} | Reserved={v['reserved']}")

        elif parts[0] == "quit":
            break
        else:
            print("[?] Lenh khong hop le. Go 'status' hoac xem huong dan phia tren.")


def main():
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="Python_Parking_Server")
    client.on_connect = on_connect
    client.on_message = on_message

    client.connect(BROKER_IP, BROKER_PORT, keepalive=60)
    client.loop_start()

    time.sleep(0.5)
    console_cli(client)

    client.loop_stop()
    client.disconnect()


if __name__ == "__main__":
    main()