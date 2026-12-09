package com.waternet.backend.iot.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.mapper.PipeDeviceMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IoT 设备注册表：启动时加载在线未删除设备，按 mqtt_clientid / device_id 快速索引。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IotDeviceRegistryService {

    private final PipeDeviceMapper deviceMapper;

    /** key = mqtt_clientid（小写） */
    private final Map<String, PipeDevice> byMqttClientId = new ConcurrentHashMap<>();

    /** key = device_id */
    private final Map<String, PipeDevice> byDeviceId = new ConcurrentHashMap<>();

    /** 应用就绪后加载（确保演示种子数据已写入） */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        reload();
    }

    /** 手动或启动时重新加载设备索引 */
    public void reload() {
        byMqttClientId.clear();
        byDeviceId.clear();

        deviceMapper.selectList(new LambdaQueryWrapper<PipeDevice>()
                        .eq(PipeDevice::getIsDelete, false))
                .forEach(device -> {
                    byDeviceId.put(device.getDeviceId(), device);
                    if (device.getMqttClientid() != null) {
                        byMqttClientId.put(device.getMqttClientid().trim().toLowerCase(), device);
                    }
                });

        log.info("IoT 设备注册表已加载: 总数={}, MQTT可识别={}", byDeviceId.size(), byMqttClientId.size());
    }

    public PipeDevice findByMqttClientId(String mqttClientId) {
        if (mqttClientId == null) {
            return null;
        }
        return byMqttClientId.get(mqttClientId.trim().toLowerCase());
    }

    public PipeDevice findByDeviceId(String deviceId) {
        if (deviceId == null) {
            return null;
        }
        return byDeviceId.get(deviceId.trim());
    }

    public String resolveDeviceName(String deviceId) {
        PipeDevice device = findByDeviceId(deviceId);
        if (device == null || device.getDeviceName() == null || device.getDeviceName().isBlank()) {
            return deviceId;
        }
        return device.getDeviceName();
    }

    /** 设备是否允许接入（存在、未删除、在线） */
    public boolean isOnline(PipeDevice device) {
        return device != null
                && !Boolean.TRUE.equals(device.getIsDelete())
                && Boolean.TRUE.equals(device.getDeviceStatus());
    }

    public boolean supportsMqttTelemetry(PipeDevice device) {
        if (device == null || device.getDeviceType() == null) {
            return false;
        }
        short type = device.getDeviceType();
        return type == DeviceType.PRESSURE_METER.getValue()
                || type == DeviceType.NOISE_RECORDER.getValue();
    }

    public boolean supportsModbusFlow(PipeDevice device) {
        return device != null
                && device.getDeviceType() != null
                && device.getDeviceType() == DeviceType.ELECTROMAGNETIC_FLOWMETER.getValue();
    }

    public java.util.Collection<PipeDevice> findAll() {
        return byDeviceId.values();
    }
}
