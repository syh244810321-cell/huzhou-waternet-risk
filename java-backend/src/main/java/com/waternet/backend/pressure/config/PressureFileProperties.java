package com.waternet.backend.pressure.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 压力调度配置文件路径，对应 {@code application-dev.yml} 中 {@code waternet.pressure} 节点。
 *
 * <p>默认配置从 classpath 只读加载；用户配置写入外部可写路径（避免 JAR 内资源不可写）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "waternet.pressure")
public class PressureFileProperties {

    /**
     * 出厂默认配置 classpath 路径（只读）。
     */
    private String defaultConfigClasspath = "classpath:default-config.yml";

    /**
     * 用户自定义配置外部文件路径（可读写）。
     * 演示环境默认 {@code ./config/config.yml}，相对进程工作目录。
     */
    private String userConfigFile = "./config/config.yml";

    /**
     * classpath 内用户配置模板，首次启动时复制到 {@link #userConfigFile}。
     */
    private String userConfigTemplateClasspath = "classpath:config.yml";
}
