package com.waternet.backend.emergency.service;

import com.waternet.backend.emergency.dto.BurstSimulateResponse;
import com.waternet.backend.emergency.dto.EmergencyActiveStateDto;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicReference;

/** 内存态：当前爆管应急推演结果（供 GIS 一张图与调度台轮询）。 */
@Service
public class EmergencyActiveStateService {

    private final AtomicReference<EmergencyActiveStateDto> activeState =
            new AtomicReference<>(EmergencyActiveStateDto.builder().active(false).build());

    public void activate(EmergencyActiveStateDto state) {
        activeState.set(state);
    }

    public void clear() {
        activeState.set(EmergencyActiveStateDto.builder().active(false).build());
    }

    public EmergencyActiveStateDto current() {
        return activeState.get();
    }

    public BurstSimulateResponse currentSimulation() {
        EmergencyActiveStateDto state = activeState.get();
        return state != null && state.isActive() ? state.getSimulation() : null;
    }
}
