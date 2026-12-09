package com.waternet.backend.zeromq.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * ZeroMQ 订阅客户端运行状态（选做 HTTP 查询接口响应）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ZeroMqStatusResponse {

    /** 是否启用 ZeroMQ 模块 */
    private boolean enabled;

    /** 当前是否已连接并监听 */
    private boolean connected;

    /** 连接地址 */
    private String connectAddress;

    /** 已订阅主题列表 */
    private List<String> subscribedTopics;

    /** 监听线程是否存活 */
    private boolean listenerThreadAlive;

    /** 最后一次成功接收消息时间 */
    private LocalDateTime lastMessageTime;

    /** 各主题累计接收消息数 */
    private Map<String, Long> messageCountByTopic;

    /** 最后一次错误信息（无则为 null） */
    private String lastError;

    /** 服务启动时间 */
    private LocalDateTime startedAt;
}
