package com.waternet.backend.device.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 新增管网设备请求。
 */
@Data
public class DeviceCreateRequest {

    /** 设备类型：1=压力计 2=噪声记录仪 3=电动阀门 4=电磁流量计 */
    @NotNull(message = "设备类型不能为空")
    private Short deviceType;

    @NotNull(message = "所属DMA分区不能为空")
    private Integer zoneId;

    @NotBlank(message = "设备名称不能为空")
    @Size(max = 48, message = "设备名称长度不能超过48")
    private String deviceName;

    @NotBlank(message = "MQTT接入标识不能为空")
    @Size(max = 64, message = "MQTT接入标识长度不能超过64")
    private String mqttClientid;

    /** 安装时间，为空时默认取系统当前时间 */
    private LocalDateTime installTime;

    /**
     * 设备用途：0=通用/未分类（默认）, 1=进水监测, 2=用水终端。
     */
    private Short deviceUse;
}
