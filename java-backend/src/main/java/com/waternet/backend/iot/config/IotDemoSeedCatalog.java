package com.waternet.backend.iot.config;

import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.dma.enums.DeviceUse;

import java.util.List;

/**
 * IoT 联调演示数据目录：湖州水务单分区共 14 台设备。
 *
 * <p>分区功能保留多分区能力，但演示数据默认只有 1 个分区（zone_id = 1）。</p>
 *
 * <p>与 Python {@code demo_model.py}、{@code application-dev.yml} Modbus 映射严格对齐。</p>
 */
public final class IotDemoSeedCatalog {

    private IotDemoSeedCatalog() {
    }

    public record ZoneSpec(String code, String name, String remark) {
    }

    /**
     * @param modbusUnitId Modbus 从站单元号；MQTT 专用设备为 {@code null}
     * @param pipeNo       安装管段编号（对应 pipe_topology.pipe_no）
     */
    public record DeviceSpec(
            String deviceId,
            String deviceName,
            DeviceType type,
            String mqttClientId,
            DeviceUse deviceUse,
            Integer modbusUnitId,
            String pipeNo
    ) {
        public boolean isModbus() {
            return modbusUnitId != null;
        }

        public boolean isMqttTelemetry() {
            return type == DeviceType.PRESSURE_METER || type == DeviceType.NOISE_RECORDER;
        }
    }

    public static final List<ZoneSpec> ZONES = List.of(
            new ZoneSpec("DMA-HZ-01", "湖州水务DMA",
                    "演示分区：湖州水务单分区，基线取自 risk_pipe 实际管段属性")
    );

    /**
     * 14 台演示设备（湖州水务单分区）。
     *
     * <p>6 流量计 + <b>5 压力计</b> + 3 噪声记录仪。</p>
     *
     * <p>流量计与管段一一对应，保证每条管段都能读到自己的流量：
     * IN→P-1（水源）、TA→P-2、TB→P-3、F4→P-4、F5→P-5、F6→P-6。
     * 压力计 PA~PE 分散在 5 条真实管段上，与流量计配对读取压力。</p>
     *
     * <p>噪声记录仪只上报 dB 与主频，不做波形与跨传感器定位。N1/N2 布在主管段
     * IN→TA 两端，仅用于前端"两点之间落点"的几何演示（默认关闭）。</p>
     *
     * <p>压力计布点由 {@code scripts/ml/benchmark_pressure_localization.py} 扫出。</p>
     */
    public static final List<DeviceSpec> DEVICES = List.of(
            new DeviceSpec("HZ01-IN", "湖州水务-进水表(P-1)",   DeviceType.ELECTROMAGNETIC_FLOWMETER, "hz01-in",    DeviceUse.INFLOW,   1, "P-1"),
            new DeviceSpec("HZ01-TA", "湖州水务-末梢表A(P-2)",  DeviceType.ELECTROMAGNETIC_FLOWMETER, "hz01-ta",    DeviceUse.TERMINAL, 2, "P-2"),
            new DeviceSpec("HZ01-TB", "湖州水务-末梢表B(P-3)",  DeviceType.ELECTROMAGNETIC_FLOWMETER, "hz01-tb",    DeviceUse.TERMINAL, 3, "P-3"),
            new DeviceSpec("HZ01-F4", "湖州水务-流量计F4(P-4)", DeviceType.ELECTROMAGNETIC_FLOWMETER, "hz01-f4",    DeviceUse.GENERAL,  4, "P-4"),
            new DeviceSpec("HZ01-F5", "湖州水务-流量计F5(P-5)", DeviceType.ELECTROMAGNETIC_FLOWMETER, "hz01-f5",    DeviceUse.GENERAL,  5, "P-5"),
            new DeviceSpec("HZ01-F6", "湖州水务-流量计F6(P-6)", DeviceType.ELECTROMAGNETIC_FLOWMETER, "hz01-f6",    DeviceUse.GENERAL,  6, "P-6"),
            new DeviceSpec("HZ01-PA", "湖州水务-压力A(P-4)",    DeviceType.PRESSURE_METER,            "hz01-pr-a",  DeviceUse.GENERAL,  null, "P-4"),
            new DeviceSpec("HZ01-PB", "湖州水务-压力B(P-5)",    DeviceType.PRESSURE_METER,            "hz01-pr-b",  DeviceUse.GENERAL,  null, "P-5"),
            new DeviceSpec("HZ01-PC", "湖州水务-压力C(P-2)",    DeviceType.PRESSURE_METER,            "hz01-pr-c",  DeviceUse.GENERAL,  null, "P-2"),
            new DeviceSpec("HZ01-PD", "湖州水务-压力D(P-3)",    DeviceType.PRESSURE_METER,            "hz01-pr-d",  DeviceUse.GENERAL,  null, "P-3"),
            new DeviceSpec("HZ01-PE", "湖州水务-压力E(P-6)",    DeviceType.PRESSURE_METER,            "hz01-pr-e",  DeviceUse.GENERAL,  null, "P-6"),
            new DeviceSpec("HZ01-NO", "湖州水务-噪声仪(P-6)",   DeviceType.NOISE_RECORDER,            "hz01-noise", DeviceUse.GENERAL,  null, "P-6"),
            new DeviceSpec("HZ01-N1", "湖州水务-相关仪上游",    DeviceType.NOISE_RECORDER,            "hz01-n1",    DeviceUse.GENERAL,  null, "P-2"),
            new DeviceSpec("HZ01-N2", "湖州水务-相关仪下游",    DeviceType.NOISE_RECORDER,            "hz01-n2",    DeviceUse.GENERAL,  null, "P-2")
    );
}