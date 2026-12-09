package com.waternet.backend.iot.dto.message;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * MQTT 无线设备遥测 JSON 消息体。
 *
 * <p>压力计（device_type=1）上报 {@code pressValue}；
 * 噪声记录仪（device_type=2）上报 {@code noiseFreq}/{@code noiseDb}/{@code rawBinary}。</p>
 *
 * <pre>{@code
 * // 压力计示例
 * {
 *   "version": "1.0",
 *   "collectTime": "2026-06-14 10:20:00",
 *   "pressValue": 0.45
 * }
 *
 * // 噪声记录仪示例
 * {
 *   "version": "1.0",
 *   "collectTime": "2026-06-14 10:20:00",
 *   "noiseFreq": 125.5,
 *   "noiseDb": 42.3,
 *   "rawBinary": "AQIDBA=="
 * }
 * }</pre>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class MqttTelemetryMessage {

    /** 协议版本，当前固定 1.0 */
    private String version;

    /** 采集时刻，对齐 collect_time 语义 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime collectTime;

    /** 压力值（MPa），压力计专用，值域 0~1.6 */
    private BigDecimal pressValue;

    /** 声波频率（Hz），噪声记录仪专用，值域 20~2000 */
    private BigDecimal noiseFreq;

    /** 噪声分贝（dB），噪声记录仪专用 */
    private BigDecimal noiseDb;

    /** 原始二进制采样（Base64），噪声记录仪可选 */
    private String rawBinary;
}
