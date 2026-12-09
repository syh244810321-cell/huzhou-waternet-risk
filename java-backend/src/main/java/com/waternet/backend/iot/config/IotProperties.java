package com.waternet.backend.iot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 物联网数据接入配置，对应 {@code application-dev.yml} 中 {@code waternet.iot} 节点。
 *
 * <p>涵盖 MQTT 无线设备订阅、Modbus TCP 有线设备轮询及演示数据种子开关。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "waternet.iot")
public class IotProperties {

    /** 是否启用 IoT 数据接入（MQTT + Modbus） */
    private boolean enabled = true;

    private Mqtt mqtt = new Mqtt();
    private Modbus modbus = new Modbus();
    private DemoSeed demoSeed = new DemoSeed();
    private Threshold threshold = new Threshold();

    @Data
    public static class Mqtt {
        private boolean enabled = true;
        /** MQTT Broker 地址，如 {@code tcp://127.0.0.1:1883} */
        private String brokerUrl = "tcp://127.0.0.1:1883";
        /** Java 订阅端 Client ID，须全局唯一 */
        private String clientId = "waternet-java-iot";
        /** 遥测主题模板，{@code +} 匹配 mqtt_clientid */
        private String subscribeTopic = "waternet/device/+/telemetry";
        private int connectTimeoutSec = 10;
        private long reconnectIntervalMs = 5_000;
        private long threadRestartDelayMs = 3_000;
    }

    @Data
    public static class Modbus {
        private boolean enabled = true;
        private String host = "127.0.0.1";
        private int port = 5020;
        /** 轮询间隔（毫秒），与 Python 模拟器刷新周期对齐 */
        private long pollIntervalMs = 5_000;
        private int connectTimeoutMs = 3_000;
        /** 从站单元号 → 设备 ID 映射 */
        private List<ModbusDeviceMapping> devices = new ArrayList<>();
    }

    @Data
    public static class ModbusDeviceMapping {
        /** pipe_device.device_id */
        private String deviceId;
        /** Modbus 从站单元号（Unit ID） */
        private int unitId;
        /** 保持寄存器起始地址（0-based） */
        private int registerStart = 0;
        /** 读取寄存器数量：0=流量缩放值，1=压力缩放值 */
        private int registerCount = 2;
    }

    @Data
    public static class DemoSeed {
        /** 首次启动时写入演示分区与设备（与 Python 模拟器配置对齐） */
        private boolean enabled = true;
    }

    @Data
    public static class Threshold {
        /** 低压预警阈值（MPa） */
        private double pressLow = 0.20;
        /** 高压预警阈值（MPa） */
        private double pressHigh = 1.40;
        /** 流量突增预警阈值（m³/h） */
        private double flowSpike = 450.0;
    }
}
