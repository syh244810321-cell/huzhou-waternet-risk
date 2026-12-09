package com.waternet.backend.device.dto.request;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 修改管网设备基础信息请求（device_id 不可修改）。
 * 所有字段均为可选，仅传入非 null 字段时才进行覆盖。
 */
@Data
public class DeviceUpdateRequest {

    private Short deviceType;

    private Integer zoneId;

    @Size(max = 48, message = "设备名称长度不能超过48")
    private String deviceName;

    private Boolean deviceStatus;

    @Size(max = 64, message = "MQTT接入标识长度不能超过64")
    private String mqttClientid;

    private LocalDateTime installTime;

    /**
     * 设备用途：0=通用/未分类, 1=进水监测, 2=用水终端。
     */
    private Short deviceUse;
}
