package com.waternet.backend.iot.listener;

import com.waternet.backend.iot.config.IotProperties;
import com.waternet.backend.iot.dto.message.MqttTelemetryMessage;
import com.waternet.backend.iot.protocol.IotMessageProtocol;
import com.waternet.backend.iot.service.IotDataIngestService;
import com.waternet.backend.iot.service.IotDataValidationService;
import com.waternet.backend.iot.service.IotStatusService;
import com.waternet.backend.zeromq.util.ZmqJsonCodec;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MQTT 无线设备订阅客户端：连接 Broker、订阅遥测主题、解析 JSON 并入库。
 *
 * <p>运行在独立守护线程，支持断连自动重连，不阻塞 Spring Boot Web 主线程。</p>
 */
@Slf4j
@Component
public class MqttSubscriberClient {

    private final IotProperties properties;
    private final IotStatusService statusService;
    private final IotDataValidationService validationService;
    private final IotDataIngestService ingestService;
    private final ZmqJsonCodec jsonCodec;

    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private Thread listenerThread;
    private MqttClient mqttClient;

    public MqttSubscriberClient(IotProperties properties,
                                IotStatusService statusService,
                                IotDataValidationService validationService,
                                IotDataIngestService ingestService,
                                ZmqJsonCodec jsonCodec) {
        this.properties = properties;
        this.statusService = statusService;
        this.validationService = validationService;
        this.ingestService = ingestService;
        this.jsonCodec = jsonCodec;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!properties.isEnabled() || !properties.getMqtt().isEnabled()) {
            log.info("MQTT 订阅客户端已禁用");
            return;
        }
        startListenerThread();
    }

    @PreDestroy
    public void shutdown() {
        shutdown.set(true);
        running.set(false);
        disconnectQuietly();
        if (listenerThread != null) {
            listenerThread.interrupt();
            try {
                listenerThread.join(3_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        statusService.markMqttConnected(false);
        statusService.markMqttListenerAlive(false);
        log.info("MQTT 订阅客户端已优雅关闭");
    }

    private void startListenerThread() {
        if (running.get()) {
            return;
        }
        listenerThread = new Thread(this::listenLoop, "mqtt-subscriber");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    private void listenLoop() {
        IotProperties.Mqtt mqtt = properties.getMqtt();

        while (!shutdown.get()) {
            running.set(true);
            statusService.markMqttListenerAlive(true);
            try {
                connectAndSubscribe(mqtt);
                while (!shutdown.get() && running.get() && mqttClient != null && mqttClient.isConnected()) {
                    sleep(1_000);
                }
            } catch (Exception ex) {
                log.error("MQTT 监听线程异常: {}", ex.getMessage(), ex);
                statusService.markMqttError(ex.getMessage());
            } finally {
                disconnectQuietly();
                statusService.markMqttConnected(false);
            }

            if (shutdown.get()) {
                break;
            }

            log.warn("MQTT 连接断开，{}ms 后重连", mqtt.getReconnectIntervalMs());
            statusService.markMqttListenerAlive(false);
            sleep(mqtt.getReconnectIntervalMs());
        }

        running.set(false);
        statusService.markMqttListenerAlive(false);
    }

    private void connectAndSubscribe(IotProperties.Mqtt mqtt) throws MqttException {
        disconnectQuietly();

        mqttClient = new MqttClient(mqtt.getBrokerUrl(), mqtt.getClientId(), new MemoryPersistence());

        MqttConnectOptions options = new MqttConnectOptions();
        options.setAutomaticReconnect(false);
        options.setCleanSession(true);
        options.setConnectionTimeout(mqtt.getConnectTimeoutSec());
        options.setKeepAliveInterval(30);

        mqttClient.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverUri) {
                statusService.markMqttConnected(true);
                log.info("MQTT 已连接: {}, reconnect={}", serverUri, reconnect);
            }

            @Override
            public void connectionLost(Throwable cause) {
                statusService.markMqttConnected(false);
                running.set(false);
                log.warn("MQTT 连接丢失: {}", cause != null ? cause.getMessage() : "unknown");
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                handleMessage(topic, message);
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
                // 订阅端不发布
            }
        });

        log.info("MQTT 连接中: broker={}, clientId={}", mqtt.getBrokerUrl(), mqtt.getClientId());
        mqttClient.connect(options);
        mqttClient.subscribe(mqtt.getSubscribeTopic(), 0);
        statusService.markMqttConnected(true);
        log.info("MQTT 已订阅主题: {}", mqtt.getSubscribeTopic());
    }

    private void handleMessage(String topic, MqttMessage message) {
        statusService.recordMqttMessage();

        String mqttClientId = extractMqttClientId(topic);
        if (mqttClientId == null) {
            log.warn("无法从主题解析 mqtt_clientid，已忽略: topic={}", topic);
            return;
        }

        String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
        MqttTelemetryMessage telemetry = jsonCodec.parse(payload, MqttTelemetryMessage.class, "MQTT_TELEMETRY");
        if (telemetry == null) {
            return;
        }

        var reading = validationService.normalizeMqtt(mqttClientId, telemetry);
        ingestService.ingest(reading);
    }

    /**
     * 从 {@code waternet/device/{mqttClientId}/telemetry} 提取 clientId。
     */
    String extractMqttClientId(String topic) {
        if (topic == null || !topic.startsWith(IotMessageProtocol.MQTT_TOPIC_PREFIX)) {
            return null;
        }
        String remainder = topic.substring(IotMessageProtocol.MQTT_TOPIC_PREFIX.length());
        int slash = remainder.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        return remainder.substring(0, slash);
    }

    private void disconnectQuietly() {
        if (mqttClient == null) {
            return;
        }
        try {
            if (mqttClient.isConnected()) {
                mqttClient.disconnect();
            }
            mqttClient.close();
        } catch (Exception ignored) {
            // 关闭阶段忽略
        }
        mqttClient = null;
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
