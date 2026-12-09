package com.waternet.backend.iot.protocol;

/**
 * 物联网接入协议常量（MQTT 遥测 JSON + Modbus 寄存器映射约定）。
 *
 * <p>Java 后端、Python {@code iot_sim_demo.py} 模拟器须严格遵循本约定，保证联调一致。</p>
 *
 * <h2>MQTT 遥测</h2>
 * <ul>
 *   <li>主题：{@link #MQTT_TOPIC_TELEMETRY_TEMPLATE}</li>
 *   <li>设备识别：主题段中的 {@code mqtt_clientid} 对应 {@code pipe_device.mqtt_clientid}</li>
 *   <li>消息体：UTF-8 JSON，字段见 {@link com.waternet.backend.iot.dto.message.MqttTelemetryMessage}</li>
 * </ul>
 *
 * <h2>Modbus TCP 保持寄存器（Holding Register，0-based）</h2>
 * <ul>
 *   <li>HR[0]：流量 × {@link #MODBUS_FLOW_SCALE}，uint16，对应 0~500.00 m³/h</li>
 *   <li>HR[1]：压力 × {@link #MODBUS_PRESS_SCALE}，uint16，对应 0~1.600 MPa</li>
 * </ul>
 */
public final class IotMessageProtocol {

    /** 协议版本 */
    public static final String VERSION = "1.0";

    /** 日期时间格式 */
    public static final String DATETIME_PATTERN = "yyyy-MM-dd HH:mm:ss";

    /** MQTT 遥测主题：{@code waternet/device/{mqttClientId}/telemetry} */
    public static final String MQTT_TOPIC_PREFIX = "waternet/device/";
    public static final String MQTT_TOPIC_SUFFIX = "/telemetry";
    public static final String MQTT_TOPIC_TELEMETRY_TEMPLATE = MQTT_TOPIC_PREFIX + "+" + MQTT_TOPIC_SUFFIX;

    /** Modbus 流量寄存器缩放因子（寄存器值 / 100 = m³/h） */
    public static final int MODBUS_FLOW_SCALE = 100;

    /** Modbus 压力寄存器缩放因子（寄存器值 / 1000 = MPa） */
    public static final int MODBUS_PRESS_SCALE = 1000;

    /** 噪声频率下限 Hz */
    public static final double NOISE_FREQ_MIN = 20.0;

    /** 噪声频率上限 Hz */
    public static final double NOISE_FREQ_MAX = 2000.0;

    /** 噪声分贝合理上限 dB */
    public static final double NOISE_DB_MAX = 120.0;

    private IotMessageProtocol() {
    }
}
