package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 受影响设备（GIS 点位高亮：损坏 / 停水）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AffectedDeviceDto {

    private String deviceId;

    private String deviceName;

    private Integer zoneId;

    /** DAMAGED=爆管损坏设备  OUTAGE=停水范围内设备  ISOLATED=隔离边界设备 */
    private String status;
}
