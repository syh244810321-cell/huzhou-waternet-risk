package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** 当前进行中的爆管应急态势（自动检测或手工推演）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmergencyActiveStateDto {

    private boolean active;
    private String triggerSource;
    private String triggerDeviceId;
    private String triggerDeviceName;
    private String abnormalType;
    private LocalDateTime detectedAt;
    private BurstSimulateResponse simulation;
}
