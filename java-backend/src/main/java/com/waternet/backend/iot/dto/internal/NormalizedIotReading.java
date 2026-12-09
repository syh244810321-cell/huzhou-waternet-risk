package com.waternet.backend.iot.dto.internal;

import com.waternet.backend.iot.enums.IotDataSource;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 异构 IoT 原始数据标准化后的内部模型，供入库与 WebSocket 推送复用。
 */
@Data
@Builder
public class NormalizedIotReading {

    private String deviceId;
    private Integer zoneId;
    private Short deviceType;
    private LocalDateTime collectTime;
    private IotDataSource dataSource;

    /** 流量（m³/h），Modbus 电磁流量计或未来扩展 */
    private BigDecimal flowValue;

    /** 压力（MPa），MQTT 压力计或 Modbus 流量计 */
    private BigDecimal pressValue;

    /** 噪声频率（Hz），MQTT 噪声记录仪 */
    private BigDecimal noiseFreq;

    /** 噪声分贝（dB） */
    private BigDecimal noiseDb;

    /** 噪声原始二进制 */
    private byte[] rawBinary;

    private boolean abnormal;
    private String abnormalType;
}
