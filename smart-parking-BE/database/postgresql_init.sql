-- =====================================================
-- Smart Parking - PostgreSQL Schema & Seed Script
-- Matching JPA entities & Hibernate ddl-auto=validate
-- =====================================================

-- 1. SEQUENCES (allocationSize = 1)
CREATE SEQUENCE IF NOT EXISTS public.parking_spot_seq START WITH 5 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS public.users_seq START WITH 5 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS public.reservation_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS public.parking_session_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS public.payment_seq START WITH 1 INCREMENT BY 1;
CREATE SEQUENCE IF NOT EXISTS public.overnight_request_seq START WITH 1 INCREMENT BY 1;

-- 2. TABLES
CREATE TABLE IF NOT EXISTS public.parking_spots (
    id          BIGINT      NOT NULL,
    floor_code  VARCHAR(10) NOT NULL,
    spot_code   VARCHAR(20) NOT NULL,
    status      VARCHAR(20) NOT NULL DEFAULT 'AVAILABLE',
    CONSTRAINT pk_parking_spots PRIMARY KEY (id),
    CONSTRAINT uq_parking_spots_location UNIQUE (floor_code, spot_code),
    CONSTRAINT ck_parking_spots_status CHECK (status IN ('AVAILABLE', 'RESERVED', 'OCCUPIED', 'MAINTENANCE'))
);

CREATE TABLE IF NOT EXISTS public.users (
    id            BIGINT       NOT NULL,
    user_code     VARCHAR(1)   NOT NULL,
    full_name     VARCHAR(100) NOT NULL,
    license_plate VARCHAR(20)  NOT NULL,
    role          VARCHAR(20)  NOT NULL,
    status        VARCHAR(20)  NOT NULL,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_users PRIMARY KEY (id),
    CONSTRAINT uq_users_user_code UNIQUE (user_code)
);

CREATE TABLE IF NOT EXISTS public.reservations (
    id                  BIGINT       NOT NULL,
    reservation_code    VARCHAR(255) NOT NULL,
    customer_name       VARCHAR(255) NOT NULL,
    phone               VARCHAR(255),
    license_plate       VARCHAR(255) NOT NULL,
    spot_id             BIGINT       NOT NULL,
    user_id             BIGINT       NOT NULL,
    start_time          TIMESTAMP    NOT NULL,
    end_time            TIMESTAMP,
    status              VARCHAR(255) NOT NULL,
    overnight_requested BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_reservations PRIMARY KEY (id),
    CONSTRAINT uq_reservations_code UNIQUE (reservation_code),
    CONSTRAINT fk_reservations_spot FOREIGN KEY (spot_id) REFERENCES public.parking_spots (id),
    CONSTRAINT fk_reservations_user FOREIGN KEY (user_id) REFERENCES public.users (id)
);

CREATE TABLE IF NOT EXISTS public.parking_sessions (
    id                  BIGINT       NOT NULL,
    session_code        VARCHAR(30)  NOT NULL,
    exit_qr_token       VARCHAR(64)  NOT NULL,
    session_type        VARCHAR(20)  NOT NULL,
    customer_name       VARCHAR(100),
    phone               VARCHAR(20),
    license_plate       VARCHAR(20)  NOT NULL,
    overnight_requested BOOLEAN      NOT NULL DEFAULT FALSE,
    user_id             BIGINT,
    reservation_id      BIGINT,
    spot_id             BIGINT       NOT NULL,
    check_in_time       TIMESTAMP    NOT NULL,
    check_out_time      TIMESTAMP,
    status              VARCHAR(30)  NOT NULL,
    created_at          TIMESTAMP    NOT NULL,
    updated_at          TIMESTAMP    NOT NULL,
    CONSTRAINT pk_parking_sessions PRIMARY KEY (id),
    CONSTRAINT uq_parking_sessions_session_code UNIQUE (session_code),
    CONSTRAINT uq_parking_sessions_exit_qr_token UNIQUE (exit_qr_token),
    CONSTRAINT uq_parking_sessions_reservation UNIQUE (reservation_id),
    CONSTRAINT fk_parking_sessions_user FOREIGN KEY (user_id) REFERENCES public.users (id),
    CONSTRAINT fk_parking_sessions_reservation FOREIGN KEY (reservation_id) REFERENCES public.reservations (id),
    CONSTRAINT fk_parking_sessions_spot FOREIGN KEY (spot_id) REFERENCES public.parking_spots (id)
);

CREATE TABLE IF NOT EXISTS public.payments (
    id                     BIGINT         NOT NULL,
    payment_code           VARCHAR(30)    NOT NULL,
    session_id             BIGINT         NOT NULL,
    amount                 NUMERIC(15, 0) NOT NULL,
    billable_hours         INTEGER        NOT NULL,
    parking_fee            NUMERIC(15, 0) NOT NULL,
    reservation_hold_hours INTEGER        NOT NULL,
    reservation_hold_fee   NUMERIC(15, 0) NOT NULL,
    violation_nights       INTEGER        NOT NULL,
    overnight_penalty      NUMERIC(15, 0) NOT NULL,
    payment_method         VARCHAR(30)    NOT NULL,
    status                 VARCHAR(20)    NOT NULL,
    paid_at                TIMESTAMP,
    created_at             TIMESTAMP      NOT NULL,
    updated_at             TIMESTAMP      NOT NULL,
    CONSTRAINT pk_payments PRIMARY KEY (id),
    CONSTRAINT uq_payments_payment_code UNIQUE (payment_code),
    CONSTRAINT uq_payments_session UNIQUE (session_id),
    CONSTRAINT fk_payments_session FOREIGN KEY (session_id) REFERENCES public.parking_sessions (id)
);

CREATE TABLE IF NOT EXISTS public.overnight_requests (
    id                 BIGINT       NOT NULL,
    request_code       VARCHAR(30)  NOT NULL,
    parking_session_id BIGINT       NOT NULL,
    user_id            BIGINT       NOT NULL,
    license_plate      VARCHAR(20)  NOT NULL,
    night_date         DATE         NOT NULL,
    reason             VARCHAR(500) NOT NULL,
    status             VARCHAR(20)  NOT NULL,
    created_at         TIMESTAMP    NOT NULL,
    approved_at        TIMESTAMP    NOT NULL,
    cancelled_at       TIMESTAMP,
    CONSTRAINT pk_overnight_requests PRIMARY KEY (id),
    CONSTRAINT uq_overnight_request_code UNIQUE (request_code),
    CONSTRAINT uq_overnight_session_night UNIQUE (parking_session_id, night_date),
    CONSTRAINT fk_overnight_requests_session FOREIGN KEY (parking_session_id) REFERENCES public.parking_sessions (id),
    CONSTRAINT fk_overnight_requests_user FOREIGN KEY (user_id) REFERENCES public.users (id)
);

CREATE TABLE IF NOT EXISTS public.simulation_clocks (
    clock_type       VARCHAR(3)    NOT NULL,
    initial_time     TIMESTAMP     NOT NULL,
    simulated_time   TIMESTAMP     NOT NULL,
    is_running       BOOLEAN       NOT NULL DEFAULT FALSE,
    speed_multiplier NUMERIC(8, 2) NOT NULL DEFAULT 1.00,
    last_real_time   TIMESTAMPTZ,
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_simulation_clocks PRIMARY KEY (clock_type)
);

-- 3. SEED DATA
INSERT INTO public.parking_spots (id, floor_code, spot_code, status)
VALUES
    (1, 'B1', 'A01', 'AVAILABLE'),
    (2, 'B1', 'A02', 'AVAILABLE'),
    (3, 'B2', 'A01', 'AVAILABLE'),
    (4, 'B2', 'A02', 'AVAILABLE')
ON CONFLICT (id) DO NOTHING;

SELECT setval('public.parking_spot_seq', GREATEST((SELECT COALESCE(MAX(id), 0) FROM public.parking_spots), 4));

INSERT INTO public.users (id, user_code, full_name, license_plate, role, status, created_at)
VALUES
    (1, 'A', 'User A', '29A-111.11', 'USER', 'ACTIVE', CURRENT_TIMESTAMP),
    (2, 'B', 'User B', '29A-222.22', 'USER', 'ACTIVE', CURRENT_TIMESTAMP),
    (3, 'C', 'User C', '29A-333.33', 'USER', 'ACTIVE', CURRENT_TIMESTAMP),
    (4, 'D', 'User D', '29A-444.44', 'USER', 'ACTIVE', CURRENT_TIMESTAMP)
ON CONFLICT (user_code) DO NOTHING;

SELECT setval('public.users_seq', GREATEST((SELECT COALESCE(MAX(id), 0) FROM public.users), 4));

INSERT INTO public.simulation_clocks (clock_type, initial_time, simulated_time, is_running, speed_multiplier, last_real_time, updated_at)
VALUES
    ('IN', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, TRUE, 1.00, NOW(), NOW()),
    ('OUT', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, TRUE, 1.00, NOW(), NOW())
ON CONFLICT (clock_type) DO NOTHING;
