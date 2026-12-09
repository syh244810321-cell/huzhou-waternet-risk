package com.waternet.backend.emergency.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.emergency.dto.BurstSimulateRequest;
import com.waternet.backend.emergency.dto.BurstSimulateResponse;
import com.waternet.backend.emergency.dto.EmergencyActiveStateDto;
import com.waternet.backend.emergency.service.BurstSimulateService;
import com.waternet.backend.emergency.service.EmergencyActiveStateService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 应急调度接口：爆管关阀、停水范围推演。
 */
@RestController
@RequestMapping("/api/emergency")
@RequiredArgsConstructor
public class EmergencyController {

    private final BurstSimulateService burstSimulateService;
    private final EmergencyActiveStateService activeStateService;

    /**
     * 爆管关阀与停水范围推演（GIS 地图联动展示）。
     */
    @PostMapping("/simulate")
    @RequirePermission("api:emergency:simulate")
    public ApiResponse<BurstSimulateResponse> simulate(@Valid @RequestBody BurstSimulateRequest request) {
        BurstSimulateResponse result = burstSimulateService.simulate(request);
        activeStateService.activate(EmergencyActiveStateDto.builder()
                .active(true)
                .triggerSource("MANUAL")
                .detectedAt(LocalDateTime.now())
                .simulation(result)
                .build());
        return ApiResponse.ok(result);
    }

    /** 当前爆管应急态势（自动检测或手工推演结果）。 */
    @GetMapping("/active")
    @RequirePermission("api:emergency:active")
    public ApiResponse<EmergencyActiveStateDto> active() {
        return ApiResponse.ok(activeStateService.current());
    }

    /** 清除当前应急态势图层。 */
    @PostMapping("/clear")
    @RequirePermission("api:emergency:simulate")
    public ApiResponse<Void> clear() {
        activeStateService.clear();
        return ApiResponse.ok();
    }
}
