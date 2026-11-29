package com.smartparking.backend.controller;

import com.smartparking.backend.response.BarrierStatusResponse;
import com.smartparking.backend.service.MqttHardwareBridgeService;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@CrossOrigin(origins = "http://localhost:4200")
@RequestMapping("/api/v1/barrier")
public class BarrierController {

    private final MqttHardwareBridgeService mqttHardwareBridgeService;

    public BarrierController(MqttHardwareBridgeService mqttHardwareBridgeService) {
        this.mqttHardwareBridgeService = mqttHardwareBridgeService;
    }

    @GetMapping("/status")
    public BarrierStatusResponse getStatus() {
        return mqttHardwareBridgeService.getBarrierStatus();
    }

    @PostMapping("/open")
    public BarrierStatusResponse open() {
        return mqttHardwareBridgeService.publishGateCommand("OPEN");
    }

    @PostMapping("/close")
    public BarrierStatusResponse close() {
        return mqttHardwareBridgeService.publishGateCommand("CLOSE");
    }
}
