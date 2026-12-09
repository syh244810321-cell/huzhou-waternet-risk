package com.waternet.backend.iot.service;

import com.waternet.backend.iot.config.IotProperties;
import com.waternet.backend.iot.dto.response.IotStatusResponse;
import com.waternet.backend.iot.enums.IotDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * IoT 接入模块运行状态寄存器（MQTT / Modbus 连接态、入库计数）。
 */
@Slf4j
@Service
public class IotStatusService {

    private final IotProperties properties;

    private final AtomicBoolean mqttConnected = new AtomicBoolean(false);
    private final AtomicBoolean mqttListenerAlive = new AtomicBoolean(false);
    private final AtomicLong mqttMessageCount = new AtomicLong(0);
    private final AtomicReference<LocalDateTime> mqttLastMessageTime = new AtomicReference<>();
    private final AtomicReference<String> mqttLastError = new AtomicReference<>();

    private final AtomicLong modbusPollCount = new AtomicLong(0);
    private final AtomicReference<LocalDateTime> modbusLastPollTime = new AtomicReference<>();
    private final AtomicReference<LocalDateTime> modbusLastSuccessTime = new AtomicReference<>();
    private final AtomicReference<String> modbusLastError = new AtomicReference<>();

    private final Map<IotDataSource, AtomicLong> ingestCountBySource = new EnumMap<>(IotDataSource.class);
    private final AtomicReference<LocalDateTime> lastIngestTime = new AtomicReference<>();

    public IotStatusService(IotProperties properties) {
        this.properties = properties;
        for (IotDataSource source : IotDataSource.values()) {
            ingestCountBySource.put(source, new AtomicLong(0));
        }
    }

    public void markMqttConnected(boolean connected) {
        mqttConnected.set(connected);
        if (connected) {
            mqttLastError.set(null);
        }
    }

    public void markMqttListenerAlive(boolean alive) {
        mqttListenerAlive.set(alive);
    }

    public void recordMqttMessage() {
        mqttMessageCount.incrementAndGet();
        mqttLastMessageTime.set(LocalDateTime.now());
    }

    public void markMqttError(String error) {
        mqttLastError.set(error);
        mqttConnected.set(false);
    }

    public void recordModbusPoll() {
        modbusPollCount.incrementAndGet();
        modbusLastPollTime.set(LocalDateTime.now());
    }

    public void markModbusSuccess() {
        modbusLastSuccessTime.set(LocalDateTime.now());
        modbusLastError.set(null);
    }

    public void markModbusError(String error) {
        modbusLastError.set(error);
    }

    public void recordIngest(IotDataSource source) {
        ingestCountBySource.get(source).incrementAndGet();
        lastIngestTime.set(LocalDateTime.now());
    }

    public IotStatusResponse buildStatus() {
        Map<String, Long> ingestMap = new HashMap<>();
        ingestCountBySource.forEach((source, counter) -> ingestMap.put(source.name(), counter.get()));

        IotProperties.Mqtt mqtt = properties.getMqtt();
        IotProperties.Modbus modbus = properties.getModbus();

        return IotStatusResponse.builder()
                .enabled(properties.isEnabled())
                .mqtt(IotStatusResponse.MqttStatus.builder()
                        .enabled(mqtt.isEnabled())
                        .connected(mqttConnected.get())
                        .brokerUrl(mqtt.getBrokerUrl())
                        .subscribeTopic(mqtt.getSubscribeTopic())
                        .listenerThreadAlive(mqttListenerAlive.get())
                        .messageCount(mqttMessageCount.get())
                        .lastMessageTime(mqttLastMessageTime.get())
                        .lastError(mqttLastError.get())
                        .build())
                .modbus(IotStatusResponse.ModbusStatus.builder()
                        .enabled(modbus.isEnabled())
                        .host(modbus.getHost())
                        .port(modbus.getPort())
                        .pollCount(modbusPollCount.get())
                        .lastPollTime(modbusLastPollTime.get())
                        .lastSuccessTime(modbusLastSuccessTime.get())
                        .lastError(modbusLastError.get())
                        .configuredDeviceCount(modbus.getDevices().size())
                        .build())
                .ingestCountBySource(ingestMap)
                .lastIngestTime(lastIngestTime.get())
                .build();
    }
}
