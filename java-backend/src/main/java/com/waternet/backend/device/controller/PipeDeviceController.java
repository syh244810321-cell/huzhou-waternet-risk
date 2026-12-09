package com.waternet.backend.device.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.common.PageResult;
import com.waternet.backend.device.dto.request.DeviceBatchDeleteRequest;
import com.waternet.backend.device.dto.request.DeviceCreateRequest;
import com.waternet.backend.device.dto.request.DevicePageQuery;
import com.waternet.backend.device.dto.request.DeviceStatusUpdateRequest;
import com.waternet.backend.device.dto.request.DeviceUpdateRequest;
import com.waternet.backend.device.dto.response.DeviceResponse;
import com.waternet.backend.device.dto.response.DeviceStatisticsResponse;
import com.waternet.backend.device.dto.response.MqttClientidCheckResponse;
import com.waternet.backend.device.service.PipeDeviceService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管网设备台账 REST 接口。
 */
@RestController
@RequestMapping("/api/device")
@RequiredArgsConstructor
public class PipeDeviceController {

    private final PipeDeviceService pipeDeviceService;

    @PostMapping
    @RequirePermission("api:device:create")
    public ApiResponse<DeviceResponse> create(@Valid @RequestBody DeviceCreateRequest request) {
        return ApiResponse.ok(pipeDeviceService.create(request));
    }

    /** 全量列表（无分页），静态路径须置于 /{deviceId} 之前 */
    @GetMapping("/list")
    @RequirePermission("api:device:list")
    public ApiResponse<List<DeviceResponse>> list() {
        return ApiResponse.ok(pipeDeviceService.listAll());
    }

    @GetMapping("/page")
    @RequirePermission("api:device:page")
    public ApiResponse<PageResult<DeviceResponse>> page(@Valid DevicePageQuery query) {
        return ApiResponse.ok(pipeDeviceService.page(query));
    }

    @GetMapping("/statistics")
    @RequirePermission("api:device:statistics")
    public ApiResponse<DeviceStatisticsResponse> statistics() {
        return ApiResponse.ok(pipeDeviceService.statistics());
    }

    /** 前端异步校验 MQTT 接入标识唯一性 */
    @GetMapping("/check-mqtt")
    @RequirePermission("api:device:check-mqtt")
    public ApiResponse<MqttClientidCheckResponse> checkMqtt(
            @RequestParam String mqttClientid,
            @RequestParam(required = false) String excludeDeviceId) {
        return ApiResponse.ok(pipeDeviceService.checkMqttClientid(mqttClientid, excludeDeviceId));
    }

    @GetMapping("/zone/{zoneId}")
    @RequirePermission("api:device:zone-list")
    public ApiResponse<List<DeviceResponse>> listByZone(@PathVariable Integer zoneId) {
        return ApiResponse.ok(pipeDeviceService.listByZone(zoneId));
    }

    @DeleteMapping("/batch")
    @RequirePermission("api:device:batch-delete")
    public ApiResponse<Void> batchDelete(@Valid @RequestBody DeviceBatchDeleteRequest request) {
        pipeDeviceService.batchDelete(request);
        return ApiResponse.ok();
    }

    @PutMapping("/status/{deviceId}")
    @RequirePermission("api:device:update-status")
    public ApiResponse<DeviceResponse> updateStatus(@PathVariable String deviceId,
                                                    @Valid @RequestBody DeviceStatusUpdateRequest request) {
        return ApiResponse.ok(pipeDeviceService.updateStatus(deviceId, request));
    }

    @GetMapping("/{deviceId}")
    @RequirePermission("api:device:view")
    public ApiResponse<DeviceResponse> get(@PathVariable String deviceId) {
        return ApiResponse.ok(pipeDeviceService.getById(deviceId));
    }

    @PutMapping("/{deviceId}")
    @RequirePermission("api:device:update")
    public ApiResponse<DeviceResponse> update(@PathVariable String deviceId,
                                              @Valid @RequestBody DeviceUpdateRequest request) {
        return ApiResponse.ok(pipeDeviceService.update(deviceId, request));
    }

    @DeleteMapping("/{deviceId}")
    @RequirePermission("api:device:delete")
    public ApiResponse<Void> delete(@PathVariable String deviceId) {
        pipeDeviceService.delete(deviceId);
        return ApiResponse.ok();
    }
}
