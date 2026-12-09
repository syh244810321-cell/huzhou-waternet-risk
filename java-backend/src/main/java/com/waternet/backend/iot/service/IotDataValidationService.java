package com.waternet.backend.iot.service;

import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.iot.config.IotProperties;
import com.waternet.backend.iot.dto.internal.NormalizedIotReading;
import com.waternet.backend.iot.dto.message.MqttTelemetryMessage;
import com.waternet.backend.iot.enums.IotAbnormalType;
import com.waternet.backend.iot.enums.IotDataSource;
import com.waternet.backend.iot.protocol.IotMessageProtocol;
import com.waternet.backend.zeromq.protocol.ZmqMessageProtocol;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Base64;

/**
 * IoT 异构数据校验与标准化服务。
 *
 * <p>脏数据统一丢弃并记录 WARN 日志，通过校验的数据转换为 {@link NormalizedIotReading}。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IotDataValidationService {

    private static final BigDecimal FLOW_MAX = BigDecimal.valueOf(ZmqMessageProtocol.FLOW_MAX);
    private static final BigDecimal PRESS_MAX = BigDecimal.valueOf(ZmqMessageProtocol.PRESS_MAX);
    private static final BigDecimal NOISE_FREQ_MIN = BigDecimal.valueOf(IotMessageProtocol.NOISE_FREQ_MIN);
    private static final BigDecimal NOISE_FREQ_MAX = BigDecimal.valueOf(IotMessageProtocol.NOISE_FREQ_MAX);
    private static final BigDecimal NOISE_DB_MAX = BigDecimal.valueOf(IotMessageProtocol.NOISE_DB_MAX);

    private final IotProperties properties;
    private final IotDeviceRegistryService deviceRegistry;

    /**
     * 解析 MQTT 遥测并标准化。
     *
     * @param mqttClientId 从主题提取的 mqtt_clientid
     * @return 标准化读数；校验失败返回 {@code null}
     */
    public NormalizedIotReading normalizeMqtt(String mqttClientId, MqttTelemetryMessage message) {
        if (message == null) {
            log.warn("MQTT 消息体为空，已丢弃: clientId={}", mqttClientId);
            return null;
        }

        if (!IotMessageProtocol.VERSION.equals(message.getVersion())) {
            log.warn("MQTT 协议版本不匹配，已丢弃: clientId={}, version={}", mqttClientId, message.getVersion());
            return null;
        }

        PipeDevice device = deviceRegistry.findByMqttClientId(mqttClientId);
        if (device == null) {
            log.warn("MQTT 设备未注册，已丢弃: mqttClientId={}", mqttClientId);
            return null;
        }
        if (!deviceRegistry.isOnline(device)) {
            log.warn("MQTT 设备离线或未启用，已丢弃: deviceId={}", device.getDeviceId());
            return null;
        }
        if (!deviceRegistry.supportsMqttTelemetry(device)) {
            log.warn("设备类型不支持 MQTT 遥测，已丢弃: deviceId={}, type={}",
                    device.getDeviceId(), device.getDeviceType());
            return null;
        }

        LocalDateTime collectTime = message.getCollectTime();
        if (collectTime == null) {
            log.warn("MQTT collectTime 缺失，已丢弃: deviceId={}", device.getDeviceId());
            return null;
        }

        NormalizedIotReading.NormalizedIotReadingBuilder builder = NormalizedIotReading.builder()
                .deviceId(device.getDeviceId())
                .zoneId(device.getZoneId())
                .deviceType(device.getDeviceType())
                .collectTime(collectTime)
                .dataSource(IotDataSource.MQTT);

        if (device.getDeviceType() == com.waternet.backend.device.enums.DeviceType.PRESSURE_METER.getValue()) {
            return normalizePressureReading(builder, message.getPressValue(), device.getDeviceId());
        }

        if (device.getDeviceType() == com.waternet.backend.device.enums.DeviceType.NOISE_RECORDER.getValue()) {
            return normalizeNoiseReading(builder, message, device.getDeviceId());
        }

        return null;
    }

    /**
     * 解析 Modbus 寄存器读数并标准化。
     */
    public NormalizedIotReading normalizeModbus(PipeDevice device, int flowRaw, int pressRaw) {
        if (device == null) {
            return null;
        }
        if (!deviceRegistry.isOnline(device)) {
            log.warn("Modbus 设备离线或未启用，已丢弃: deviceId={}", device.getDeviceId());
            return null;
        }
        if (!deviceRegistry.supportsModbusFlow(device)) {
            log.warn("设备类型不支持 Modbus 流量读取，已丢弃: deviceId={}, type={}",
                    device.getDeviceId(), device.getDeviceType());
            return null;
        }

        BigDecimal flow = scale(flowRaw, IotMessageProtocol.MODBUS_FLOW_SCALE, 2);
        BigDecimal press = scale(pressRaw, IotMessageProtocol.MODBUS_PRESS_SCALE, 3);

        if (!validateFlow(flow) || !validatePress(press)) {
            return null;
        }

        AbnormalResult abnormal = detectFlowPressAbnormal(flow, press);

        return NormalizedIotReading.builder()
                .deviceId(device.getDeviceId())
                .zoneId(device.getZoneId())
                .deviceType(device.getDeviceType())
                .collectTime(LocalDateTime.now().withNano(0))
                .dataSource(IotDataSource.MODBUS_TCP)
                .flowValue(flow)
                .pressValue(press)
                .abnormal(abnormal.abnormal())
                .abnormalType(abnormal.type())
                .build();
    }

    private NormalizedIotReading normalizePressureReading(
            NormalizedIotReading.NormalizedIotReadingBuilder builder,
            BigDecimal pressValue,
            String deviceId) {

        if (pressValue == null) {
            log.warn("压力计缺少 pressValue，已丢弃: deviceId={}", deviceId);
            return null;
        }
        if (!validatePress(pressValue)) {
            return null;
        }

        AbnormalResult abnormal = detectFlowPressAbnormal(null, pressValue);

        return builder
                .pressValue(pressValue)
                .abnormal(abnormal.abnormal())
                .abnormalType(abnormal.type())
                .build();
    }

    private NormalizedIotReading normalizeNoiseReading(
            NormalizedIotReading.NormalizedIotReadingBuilder builder,
            MqttTelemetryMessage message,
            String deviceId) {

        BigDecimal noiseFreq = message.getNoiseFreq();
        BigDecimal noiseDb = message.getNoiseDb();

        if (noiseFreq == null || noiseDb == null) {
            log.warn("噪声记录仪缺少 noiseFreq/noiseDb，已丢弃: deviceId={}", deviceId);
            return null;
        }
        if (noiseFreq.compareTo(NOISE_FREQ_MIN) < 0 || noiseFreq.compareTo(NOISE_FREQ_MAX) > 0) {
            log.warn("noiseFreq 超出值域(20~2000)，已丢弃: deviceId={}, freq={}", deviceId, noiseFreq);
            return null;
        }
        if (noiseDb.compareTo(BigDecimal.ZERO) < 0 || noiseDb.compareTo(NOISE_DB_MAX) > 0) {
            log.warn("noiseDb 超出合理范围(0~120)，已丢弃: deviceId={}, db={}", deviceId, noiseDb);
            return null;
        }

        byte[] rawBinary = null;
        if (StringUtils.hasText(message.getRawBinary())) {
            try {
                rawBinary = Base64.getDecoder().decode(message.getRawBinary());
            } catch (IllegalArgumentException ex) {
                log.warn("rawBinary Base64 解码失败，已丢弃: deviceId={}", deviceId);
                return null;
            }
        }

        boolean abnormal = noiseDb.compareTo(BigDecimal.valueOf(80)) > 0;
        String abnormalType = abnormal ? IotAbnormalType.NOISE_HIGH.getCode() : IotAbnormalType.NONE.getCode();

        return builder
                .noiseFreq(noiseFreq)
                .noiseDb(noiseDb)
                .rawBinary(rawBinary)
                .abnormal(abnormal)
                .abnormalType(abnormalType)
                .build();
    }

    private boolean validateFlow(BigDecimal flow) {
        if (flow.compareTo(BigDecimal.ZERO) < 0 || flow.compareTo(FLOW_MAX) > 0) {
            log.warn("流量超出值域(0~500)，已丢弃: flow={}", flow);
            return false;
        }
        return true;
    }

    private boolean validatePress(BigDecimal press) {
        if (press.compareTo(BigDecimal.ZERO) < 0 || press.compareTo(PRESS_MAX) > 0) {
            log.warn("压力超出值域(0~1.6)，已丢弃: press={}", press);
            return false;
        }
        return true;
    }

    private AbnormalResult detectFlowPressAbnormal(BigDecimal flow, BigDecimal press) {
        IotProperties.Threshold threshold = properties.getThreshold();

        // 压力为 0 表示设备未上报/寄存器未初始化，不应触发 PRESS_LOW 刷屏
        if (press != null && press.compareTo(BigDecimal.ZERO) == 0) {
            return new AbnormalResult(false, IotAbnormalType.NONE.getCode());
        }

        if (press != null) {
            if (press.compareTo(BigDecimal.valueOf(threshold.getPressLow())) < 0) {
                return new AbnormalResult(true, IotAbnormalType.PRESS_LOW.getCode());
            }
            if (press.compareTo(BigDecimal.valueOf(threshold.getPressHigh())) > 0) {
                return new AbnormalResult(true, IotAbnormalType.PRESS_HIGH.getCode());
            }
        }
        if (flow != null && flow.compareTo(BigDecimal.valueOf(threshold.getFlowSpike())) > 0) {
            return new AbnormalResult(true, IotAbnormalType.FLOW_SPIKE.getCode());
        }
        return new AbnormalResult(false, IotAbnormalType.NONE.getCode());
    }

    private BigDecimal scale(int raw, int divisor, int scale) {
        return BigDecimal.valueOf(raw)
                .divide(BigDecimal.valueOf(divisor), scale, RoundingMode.HALF_UP);
    }

    private record AbnormalResult(boolean abnormal, String type) {
    }
}
