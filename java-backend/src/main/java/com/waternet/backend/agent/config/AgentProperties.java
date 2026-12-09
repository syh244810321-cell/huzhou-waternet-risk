package com.waternet.backend.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 智能问答配置，对应 {@code application-dev.yml} 中的 {@code waternet.agent}。
 *
 * <p>Java 只做鉴权、限流与审计网关，问答编排在 Python 智能体服务（默认 8090）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "waternet.agent")
public class AgentProperties {

    /** 是否启用智能问答 */
    private boolean enabled = true;

    /** Python 智能体服务地址 */
    private String baseUrl = "http://127.0.0.1:8090";

    /** 连接超时（毫秒） */
    private int connectTimeoutMs = 2_000;

    /** 读取超时（毫秒），需覆盖大模型生成时间 */
    private int readTimeoutMs = 25_000;

    /** 单次提问最大字符数 */
    private int maxQuestionLength = 500;

    /**
     * 当前流量/压力遥测口径：SIMULATED / MEASURED。
     * 默认项目使用模拟量，回答时必须显式标注，避免被误读为现场实测。
     */
    private String telemetryMode = "SIMULATED";
}