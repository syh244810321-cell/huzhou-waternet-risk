package com.waternet.backend.zeromq.websocket;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 实时看板 WebSocket 处理器。
 *
 * <p>前端连接 {@code /ws/dashboard} 后，接收 Python AI 预警与 IoT 读数触发的看板快照 JSON 推送。</p>
 */
@Slf4j
@Component
public class DashboardWebSocketHandler extends TextWebSocketHandler {

    private final Set<WebSocketSession> sessions = new CopyOnWriteArraySet<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.add(session);
        log.info("看板 WebSocket 已连接: sessionId={}, 当前连接数={}", session.getId(), sessions.size());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
        log.info("看板 WebSocket 已断开: sessionId={}, 当前连接数={}", session.getId(), sessions.size());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("看板 WebSocket 传输异常: sessionId={}", session.getId(), exception);
        sessions.remove(session);
    }

    /**
     * 向所有已连接客户端广播看板 JSON 快照。
     */
    public void broadcast(String jsonPayload) {
        if (sessions.isEmpty()) {
            return;
        }
        TextMessage message = new TextMessage(jsonPayload);
        for (WebSocketSession session : sessions) {
            if (session.isOpen()) {
                try {
                    session.sendMessage(message);
                } catch (IOException ex) {
                    log.warn("WebSocket 推送失败: sessionId={}", session.getId(), ex);
                }
            }
        }
    }

    public int activeSessionCount() {
        return sessions.size();
    }
}
