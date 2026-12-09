package com.waternet.backend.iot.dto.response;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * IoT 接入模块运行状态（HTTP 查询 / 运维联调）。
 */
@Data
@Builder
public class IotStatusResponse {

    private boolean enabled;

    private MqttStatus mqtt;
    private ModbusStatus modbus;

    /** 累计成功入库条数（按数据来源分类） */
    private Map<String, Long> ingestCountBySource;

    /** 最近一次成功入库时间 */
    private LocalDateTime lastIngestTime;

    @Data
    @Builder
    public static class MqttStatus {
        private boolean enabled;
        private boolean connected;
        private String brokerUrl;
        private String subscribeTopic;
        private boolean listenerThreadAlive;
        private long messageCount;
        private LocalDateTime lastMessageTime;
        private String lastError;
    }

    @Data
    @Builder
    public static class ModbusStatus {
        private boolean enabled;
        private String host;
        private int port;
        private long pollCount;
        private LocalDateTime lastPollTime;
        private LocalDateTime lastSuccessTime;
        private String lastError;
        private int configuredDeviceCount;
    }
}
