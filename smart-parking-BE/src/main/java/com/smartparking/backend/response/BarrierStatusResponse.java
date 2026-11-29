package com.smartparking.backend.response;

public record BarrierStatusResponse(
        String gateState,
        boolean carAtGate,
        boolean mqttConnected,
        String updatedAt
) {
}
