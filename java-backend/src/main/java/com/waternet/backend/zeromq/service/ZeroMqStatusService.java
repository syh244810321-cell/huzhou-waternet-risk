package com.waternet.backend.zeromq.service;

import com.waternet.backend.zeromq.config.ZeroMqProperties;
import com.waternet.backend.zeromq.dto.response.ZeroMqStatusResponse;
import lombok.Getter;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ZeroMQ 客户端运行状态寄存器，供监听线程与 HTTP 状态接口共享。
 */
@Service
public class ZeroMqStatusService {

    private final ZeroMqProperties properties;

    @Getter
    private final LocalDateTime startedAt = LocalDateTime.now();

    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean listenerThreadAlive = new AtomicBoolean(false);
    private final AtomicReference<LocalDateTime> lastMessageTime = new AtomicReference<>();
    private final AtomicReference<String> lastError = new AtomicReference<>();
    private final ConcurrentHashMap<String, Long> messageCountByTopic = new ConcurrentHashMap<>();

    public ZeroMqStatusService(ZeroMqProperties properties) {
        this.properties = properties;
    }

    public void markConnected() {
        connected.set(true);
        lastError.set(null);
    }

    public void markDisconnected(String reason) {
        connected.set(false);
        lastError.set(reason);
    }

    public void markListenerAlive(boolean alive) {
        listenerThreadAlive.set(alive);
    }

    public void recordMessage(String topic) {
        lastMessageTime.set(LocalDateTime.now());
        messageCountByTopic.merge(topic, 1L, Long::sum);
    }

    public ZeroMqStatusResponse buildStatus() {
        boolean linkUp = properties.isEnabled()
                && listenerThreadAlive.get()
                && (connected.get() || lastMessageTime.get() != null);
        return ZeroMqStatusResponse.builder()
                .enabled(properties.isEnabled())
                .connected(linkUp)
                .connectAddress(properties.resolvedPythonPubConnectAddress())
                .subscribedTopics(List.of(properties.getTopic().getPythonAiAlarm()))
                .listenerThreadAlive(listenerThreadAlive.get())
                .lastMessageTime(lastMessageTime.get())
                .messageCountByTopic(Map.copyOf(messageCountByTopic))
                .lastError(lastError.get())
                .startedAt(startedAt)
                .build();
    }
}
