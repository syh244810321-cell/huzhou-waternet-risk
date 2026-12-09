package com.waternet.backend.zeromq.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * ZeroMQ 跨语言 JSON 编解码工具。
 *
 * <p>统一使用 Spring 容器中的 {@link ObjectMapper}，保证与 REST 接口序列化行为一致。
 * 通信协议为纯 JSON，不依赖 Protobuf。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ZmqJsonCodec {

    private final ObjectMapper objectMapper;

    /**
     * 将 JSON 字符串反序列化为指定类型。
     *
     * @return 解析成功返回对象；失败返回 {@code null} 并记录 WARN 日志
     */
    public <T> T parse(String json, Class<T> type, String topicLabel) {
        try {
            return objectMapper.readValue(json, type);
        } catch (Exception ex) {
            log.warn("{} 消息非标准 JSON，解析失败已丢弃: {}", topicLabel, truncate(json), ex);
            return null;
        }
    }

    /** 对象序列化为 JSON 字符串（看板 WebSocket 推送等场景复用） */
    public String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            log.warn("JSON 序列化失败", ex);
            return null;
        }
    }

    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }
}
