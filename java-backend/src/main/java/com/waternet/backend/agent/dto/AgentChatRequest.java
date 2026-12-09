package com.waternet.backend.agent.dto;

import java.util.List;

/**
 * 智能问答请求。上下文由前端页面带入（告警卡片 / 工单详情 / 设备台账）。
 */
public record AgentChatRequest(
        String question,
        AgentContext context,
        List<AgentMessage> history,
        String sessionId) {

    public record AgentContext(
            String alarmId,
            String orderId,
            String deviceId,
            Integer zoneId,
            String zoneName,
            String pipeNo,
            Integer year) {
    }

    public record AgentMessage(String role, String content) {
    }
}