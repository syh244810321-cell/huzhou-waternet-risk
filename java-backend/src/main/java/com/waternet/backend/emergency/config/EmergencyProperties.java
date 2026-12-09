package com.waternet.backend.emergency.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 应急调度配置，对应 {@code application-dev.yml} 中 {@code waternet.emergency} 节点。
 */
@Data
@Component
@ConfigurationProperties(prefix = "waternet.emergency")
public class EmergencyProperties {

    /** 单次推演允许的最大爆管条数 */
    private int maxBurstPipes = 5;
}
