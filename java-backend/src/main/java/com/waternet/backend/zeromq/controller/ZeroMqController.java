package com.waternet.backend.zeromq.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.zeromq.dto.response.DashboardSnapshotResponse;
import com.waternet.backend.zeromq.dto.response.ZeroMqStatusResponse;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import com.waternet.backend.zeromq.service.ZeroMqStatusService;
import com.waternet.backend.zeromq.websocket.DashboardWebSocketHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * ZeroMQ 模块辅助 HTTP 接口（选做拓展）。
 *
 * <pre>
 * GET /api/zmq/status     连接状态与消息统计
 * GET /api/zmq/dashboard  看板内存快照（WebSocket 不可用时的轮询兜底）
 * </pre>
 */
@RestController
@RequestMapping("/api/zmq")
@RequiredArgsConstructor
public class ZeroMqController {

    private final ZeroMqStatusService statusService;
    private final RealtimeDashboardService dashboardService;
    private final DashboardWebSocketHandler webSocketHandler;

    /** 查询 ZeroMQ 订阅客户端当前连接状态与已订阅主题 */
    @GetMapping("/status")
    @RequirePermission("api:zmq:status")
    public ApiResponse<ZeroMqStatusResponse> status() {
        return ApiResponse.ok(statusService.buildStatus());
    }

    /** 查询实时看板内存快照（设备读数 + 最近预警） */
    @GetMapping("/dashboard")
    @RequirePermission("api:zmq:dashboard")
    public ApiResponse<DashboardSnapshotResponse> dashboard() {
        return ApiResponse.ok(dashboardService.snapshot());
    }

    /** 看板 WebSocket 连接数与缓存规模（运维辅助） */
    @GetMapping("/metrics")
    @RequirePermission("api:zmq:status")
    public ApiResponse<Map<String, Object>> metrics() {
        return ApiResponse.ok(Map.of(
                "webSocketSessions", webSocketHandler.activeSessionCount(),
                "readingCacheSize", dashboardService.readingCacheSize(),
                "alarmEventCount", dashboardService.alarmEventCount()
        ));
    }
}
