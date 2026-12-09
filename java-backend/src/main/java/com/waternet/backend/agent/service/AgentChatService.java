package com.waternet.backend.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.agent.config.AgentProperties;
import com.waternet.backend.agent.dto.AgentChatRequest;
import com.waternet.backend.auth.enums.UserRole;
import com.waternet.backend.auth.security.UserPrincipal;
import com.waternet.backend.auth.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能问答网关：鉴权后的请求转发给 Python 智能体服务，并落审计日志。
 *
 * <p>Java 不在这里拼 Prompt、不直接接触模型；它只做会话入口、上下文透传与审计，
 * 这样知识库更新与编排策略调整不需要重新发布 Java。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentChatService {

    private static final String DEGRADED_ANSWER =
            "智能问答服务暂时不可用（Python 智能体未启动或模型不可达）。"
                    + "你仍可以在「抢修工单」「实时看板」中查看本次告警的原始数据。";

    private final AgentProperties properties;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private RestClient client;

    public Map<String, Object> chat(AgentChatRequest request, String authorization) {
        if (!properties.isEnabled()) {
            return degraded("智能问答开关已关闭（waternet.agent.enabled=false）。");
        }
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        String question = request.question().trim();
        if (question.length() > properties.getMaxQuestionLength()) {
            throw new IllegalArgumentException("问题过长，请控制在 " + properties.getMaxQuestionLength() + " 字以内");
        }

        UserPrincipal principal = SecurityUtils.currentUser();
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("userId", principal.getUserId());
        user.put("userName", principal.getUsername());
        user.put("roleCodes", List.of(UserRole.fromId(principal.getRoleId()).getCode()));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("question", question);
        payload.put("context", request.context() == null ? Map.of() : request.context());
        payload.put("history", request.history() == null ? List.of() : request.history());
        payload.put("sessionId", request.sessionId());
        payload.put("user", user);

        long startedAt = System.currentTimeMillis();
        Map<String, Object> answer;
        try {
            answer = restClient().post()
                    .uri("/chat")
                    .header("Authorization", authorization == null ? "" : authorization)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
        } catch (Exception exc) {
            log.warn("智能体服务调用失败: {}", exc.getMessage());
            answer = degraded(DEGRADED_ANSWER);
        }
        if (answer == null) {
            answer = degraded(DEGRADED_ANSWER);
        }
        int latency = (int) (System.currentTimeMillis() - startedAt);
        answer.putIfAbsent("latencyMs", latency);
        audit(principal, request, answer, latency);
        return answer;
    }

    private RestClient restClient() {
        if (client == null) {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()));
            factory.setReadTimeout(Duration.ofMillis(properties.getReadTimeoutMs()));
            client = RestClient.builder()
                    .baseUrl(properties.getBaseUrl())
                    .requestFactory(factory)
                    .build();
        }
        return client;
    }

    private Map<String, Object> degraded(String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("answer", message);
        result.put("intent", "service_unavailable");
        result.put("skill", "S9");
        result.put("refused", false);
        result.put("degraded", true);
        result.put("citations", List.of());
        result.put("evidence", List.of());
        result.put("caveats", List.of("本次回答未经过大模型生成，也未引用知识库。"));
        result.put("actions", List.of());
        result.put("suggestedQuestions", List.of("如何启动智能问答服务？"));
        return result;
    }

    @SuppressWarnings("unchecked")
    private void audit(UserPrincipal principal, AgentChatRequest request,
                       Map<String, Object> answer, int latency) {
        try {
            Map<String, Object> meta = answer.get("meta") instanceof Map<?, ?> value
                    ? (Map<String, Object>) value
                    : Map.of();
            jdbc.update("""
                    INSERT INTO agent_chat_log (
                        user_id, user_name, role_codes, question, intent, skill, context,
                        tool_calls, chunk_ids, answer_json, refused, degraded, latency_ms, model
                    ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?)
                    """,
                    principal.getUserId(),
                    principal.getUsername(),
                    UserRole.fromId(principal.getRoleId()).getCode(),
                    request.question(),
                    asString(answer.get("intent")),
                    asString(answer.get("skill")),
                    toJson(request.context()),
                    toJson(meta.get("toolCalls")),
                    toJson(meta.get("chunkIds")),
                    toJson(answer),
                    Boolean.TRUE.equals(answer.get("refused")),
                    Boolean.TRUE.equals(answer.get("degraded")),
                    latency,
                    asString(meta.get("model")));
        } catch (Exception exc) {
            // 审计失败不影响用户拿到回答；表未迁移时只提示一次
            log.warn("智能问答审计写入失败（检查 db/agent_qa_migration.sql）: {}", exc.getMessage());
        }
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception exc) {
            return null;
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}