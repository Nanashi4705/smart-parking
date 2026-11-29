package com.smartparking.backend.response;

public record BarrierStatusResponse(
        String inGateState,
        String outGateState,
        String gateState,
        boolean carAtGate,
        boolean mqttConnected,
        String updatedAt
) {
}
