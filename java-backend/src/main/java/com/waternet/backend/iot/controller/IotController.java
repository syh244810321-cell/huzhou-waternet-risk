package com.waternet.backend.iot.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.iot.dto.response.IotStatusResponse;
import com.waternet.backend.iot.dto.response.IotTimeseriesResponse;
import com.waternet.backend.iot.service.IotDeviceRegistryService;
import com.waternet.backend.iot.service.IotStatusService;
import com.waternet.backend.iot.service.IotTimeseriesService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * IoT 数据接入模块 HTTP 接口（状态查询与运维辅助）。
 *
 * <pre>
 * GET  /api/iot/status          接入状态（MQTT/Modbus/入库计数）
 * POST /api/iot/reload-devices  重新加载设备注册表
 * </pre>
 */
@RestController
@RequestMapping("/api/iot")
@RequiredArgsConstructor
public class IotController {

    private final IotStatusService statusService;
    private final IotDeviceRegistryService deviceRegistry;
    private final IotTimeseriesService timeseriesService;

    @GetMapping("/status")
    @RequirePermission("api:iot:status")
    public ApiResponse<IotStatusResponse> status() {
        return ApiResponse.ok(statusService.buildStatus());
    }

    /** 查询单设备近期流量/压力时序曲线 */
    @GetMapping("/timeseries")
    @RequirePermission("api:iot:timeseries")
    public ApiResponse<IotTimeseriesResponse> timeseries(
            @RequestParam String deviceId,
            @RequestParam(defaultValue = "30") int minutes) {
        return ApiResponse.ok(timeseriesService.query(deviceId, minutes));
    }

    /** 列出可用于时序看板的设备（流量计 + 压力计） */
    @GetMapping("/chart-devices")
    @RequirePermission("api:iot:timeseries")
    public ApiResponse<List<IotTimeseriesResponse>> chartDevices() {
        return ApiResponse.ok(timeseriesService.listChartDevices());
    }

    /** 设备台账变更后手动刷新 IoT 注册表（无需重启服务） */
    @PostMapping("/reload-devices")
    @RequirePermission("api:iot:reload")
    public ApiResponse<Void> reloadDevices() {
        deviceRegistry.reload();
        return ApiResponse.ok();
    }
}
