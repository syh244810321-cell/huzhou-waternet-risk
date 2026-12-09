package com.waternet.backend.device.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 管网设备详情响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeviceResponse {

    private String deviceId;

    /** 设备友好名称 */
    private String deviceName;

    private Short deviceType;

    private String deviceTypeName;

    private Integer zoneId;

    private String zoneName;

    private LocalDateTime installTime;

    /** true=在线 false=离线 */
    private Boolean deviceStatus;

    private String mqttClientid;

    /** 设备用途值：0=通用 1=进水监测 2=用水终端 */
    private Short deviceUse;

    /** 设备用途名称，供前端展示 */
    private String deviceUseName;
}
