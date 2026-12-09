package com.waternet.backend.zeromq.listener;

import com.waternet.backend.zeromq.config.ZeroMqProperties;
import com.waternet.backend.zeromq.handler.ZmqMessageHandler;
import com.waternet.backend.zeromq.service.ZeroMqStatusService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ZeroMQ 订阅客户端：套接字创建、独立监听线程、消息分发、断连重连与线程自愈。
 *
 * <p>订阅 Python AI 研判模块发布的 {@code AI_ALARM}（{@code pythonPubConnectAddress}，默认 5556）。</p>
 *
 * <p>运行在后台守护线程，不阻塞 SpringBoot Web 主线程。
 * 项目关闭时通过 {@link PreDestroy} 优雅释放 ZMQ 资源。</p>
 */
@Slf4j
@Component
public class ZeroMqSubscriber {

    private final ZeroMqProperties properties;
    private final ZeroMqStatusService statusService;
    private final Map<String, ZmqMessageHandler> handlerByTopic;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    private Thread listenerThread;
    private ZContext context;
    private ZMQ.Socket pythonSocket;

    public ZeroMqSubscriber(ZeroMqProperties properties,
                            ZeroMqStatusService statusService,
                            List<ZmqMessageHandler> handlers) {
        this.properties = properties;
        this.statusService = statusService;
        this.handlerByTopic = new HashMap<>();
        for (ZmqMessageHandler handler : handlers) {
            this.handlerByTopic.put(handler.topic(), handler);
        }
    }

    /**
     * 应用就绪后启动监听（确保 Spring 容器与数据库连接已初始化）。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!properties.isEnabled()) {
            log.info("ZeroMQ 订阅客户端已禁用 (waternet.zmq.enabled=false)");
            return;
        }
        startListenerThread();
    }

    @PreDestroy
    public void shutdown() {
        shutdown.set(true);
        running.set(false);
        closeSocketsQuietly();
        if (listenerThread != null) {
            listenerThread.interrupt();
            try {
                listenerThread.join(3_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (context != null) {
            context.close();
            context = null;
        }
        statusService.markDisconnected("服务已关闭");
        statusService.markListenerAlive(false);
        log.info("ZeroMQ 订阅客户端已优雅关闭，资源已释放");
    }

    private void startListenerThread() {
        if (running.get()) {
            return;
        }
        listenerThread = new Thread(this::listenLoop, "zeromq-subscriber");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    /**
     * 监听主循环：连接 → 接收 → 分发；异常时重连，线程退出时自动重启。
     */
    private void listenLoop() {
        while (!shutdown.get()) {
            running.set(true);
            statusService.markListenerAlive(true);
            try {
                connectAndSubscribe();
                receiveMessages();
            } catch (Exception ex) {
                log.error("ZeroMQ 监听线程异常: {}", ex.getMessage(), ex);
                statusService.markDisconnected(ex.getMessage());
            } finally {
                closeSocketsQuietly();
                if (shutdown.get()) {
                    statusService.markDisconnected("服务已关闭");
                }
            }

            if (shutdown.get()) {
                break;
            }

            log.warn("消息监听线程异常退出或连接断开，{}ms 后尝试重启",
                    properties.getThreadRestartDelayMs());
            statusService.markListenerAlive(false);
            sleep(properties.getThreadRestartDelayMs());
            log.info("尝试重启 ZeroMQ 监听线程...");
        }
        running.set(false);
        statusService.markListenerAlive(false);
    }

    private void connectAndSubscribe() {
        closeSocketsQuietly();

        context = new ZContext();
        int recvTimeout = (int) properties.getRecvTimeoutMs();

        // Python AI_ALARM 订阅套接字
        pythonSocket = context.createSocket(SocketType.SUB);
        pythonSocket.setReceiveTimeOut(recvTimeout);
        pythonSocket.setLinger(0);
        String pythonAddress = properties.resolvedPythonPubConnectAddress();
        log.info("ZeroMQ Python 订阅端连接中: {}", pythonAddress);
        pythonSocket.connect(pythonAddress);
        String aiAlarmTopic = properties.getTopic().getPythonAiAlarm();
        pythonSocket.subscribe(aiAlarmTopic.getBytes(StandardCharsets.UTF_8));
        log.info("ZeroMQ 已订阅 Python 主题: {} @ {}", aiAlarmTopic, pythonAddress);

        statusService.markConnected();
        log.info("ZeroMQ 订阅连接成功，开始监听消息");
    }

    private void receiveMessages() {
        ZMQ.Poller poller = context.createPoller(1);
        poller.register(pythonSocket, ZMQ.Poller.POLLIN);

        while (!shutdown.get() && running.get()) {
            try {
                int ready = poller.poll(properties.getRecvTimeoutMs());
                if (ready == 0) {
                    continue;
                }

                if (poller.pollin(0)) {
                    processSocket(pythonSocket);
                }
            } catch (org.zeromq.ZMQException ex) {
                if (shutdown.get()) {
                    break;
                }
                log.error("ZeroMQ 套接字接收异常，启动重连: {}", ex.getMessage());
                statusService.markDisconnected("套接字接收异常: " + ex.getMessage());
                sleep(properties.getReconnectIntervalMs());
                connectAndSubscribe();
                poller = context.createPoller(1);
                poller.register(pythonSocket, ZMQ.Poller.POLLIN);
            }
        }
    }

    private void processSocket(ZMQ.Socket socket) {
        byte[] topicFrame = socket.recv(0);
        if (topicFrame == null) {
            return;
        }

        byte[] bodyFrame = socket.recv(0);
        if (bodyFrame == null || bodyFrame.length == 0) {
            log.warn("接收空消息体，已丢弃");
            return;
        }

        String topic = new String(topicFrame, StandardCharsets.UTF_8);
        String body = new String(bodyFrame, StandardCharsets.UTF_8);

        statusService.recordMessage(topic);
        dispatch(topic, body);
    }

    private void dispatch(String topic, String jsonBody) {
        ZmqMessageHandler handler = handlerByTopic.get(topic);
        if (handler == null) {
            log.warn("收到未注册主题消息，已忽略: topic={}", topic);
            return;
        }
        try {
            log.debug("收到消息: topic={}, bodyLength={}", topic, jsonBody.length());
            handler.handle(jsonBody);
        } catch (Exception ex) {
            log.error("消息业务处理异常: topic={}", topic, ex);
        }
    }

    private void closeSocketsQuietly() {
        if (pythonSocket != null) {
            try {
                pythonSocket.close();
            } catch (Exception ignored) {
                // 关闭阶段忽略
            }
            pythonSocket = null;
        }
        if (context != null) {
            try {
                context.close();
            } catch (Exception ignored) {
                // 关闭阶段忽略
            }
            context = null;
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
