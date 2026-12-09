package com.waternet.backend.pressure.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.common.PageResult;
import com.waternet.backend.pressure.dto.request.DevicePressureUpdateRequest;
import com.waternet.backend.pressure.dto.request.GlobalPressureUpdateRequest;
import com.waternet.backend.pressure.dto.request.ZonePressurePageQuery;
import com.waternet.backend.pressure.dto.request.ZonePressureUpdateRequest;
import com.waternet.backend.pressure.dto.response.DevicePressureResponse;
import com.waternet.backend.pressure.dto.response.GlobalPressureResponse;
import com.waternet.backend.pressure.dto.response.ZonePressureResponse;
import com.waternet.backend.pressure.service.PressureConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管网压力调度参数配置 REST 接口。
 *
 * <h2>接口清单</h2>
 * <pre>
 * GET  /api/pressure/global           查询全局压力参数
 * GET  /api/pressure/zone/list        分页查询全部分区压力参数
 * GET  /api/pressure/zone/{zoneId}    查询单个分区压力参数
 * GET  /api/pressure/device/list      查询所有单独调控的管段阈值（设备台账）
 * PUT  /api/pressure/global           修改全局压力参数（管理员）
 * PUT  /api/pressure/zone/{zoneId}    修改分区压力上下限（管理员）
 * PUT  /api/pressure/status/{zoneId}  切换分区启用/禁用状态（管理员）
 * PUT  /api/pressure/reset/global     重置全局参数为出厂默认值（管理员）
 * PUT  /api/pressure/reset/{zoneId}   重置分区参数为出厂默认值（管理员）
 * PUT  /api/pressure/device/{bh}      单独调控指定管段的预警上下限（管理员）
 * PUT  /api/pressure/device/status/{bh} 切换管段独立阈值启用状态（管理员）
 * PUT  /api/pressure/device/reset/{bh}  取消管段独立阈值，恢复沿用全局（管理员）
 * PUT  /api/pressure/device/reset      取消全部管段独立阈值，统一恢复沿用全局（管理员）
 * </pre>
 *
 * <p>管段接口的权限码沿用分区接口：{@code AuthDataInitializer} 仅在库为空时初始化权限，
 * 现网库已有数据，新增权限码不会被补录，故复用已授权的既有编码。</p>
 */
@RestController
@RequestMapping("/api/pressure")
@RequiredArgsConstructor
public class PressureController {

    private final PressureConfigService pressureConfigService;

    // ── 查询接口（普通用户可读） ──────────────────────────────

    /** 查询全局压力参数（优先 config.yml，缺失则读取 default-config.yml）。 */
    @GetMapping("/global")
    @RequirePermission("api:pressure:global-view")
    public ApiResponse<GlobalPressureResponse> getGlobal() {
        return ApiResponse.ok(pressureConfigService.getGlobalConfig());
    }

    /**
     * 分页查询全部分区压力参数，联查 dma_zone 表并过滤逻辑删除分区。
     * <p>静态路径 {@code /zone/list} 须置于 {@code /zone/{zoneId}} 之前注册。</p>
     */
    @GetMapping("/zone/list")
    @RequirePermission("api:pressure:zone-list")
    public ApiResponse<PageResult<ZonePressureResponse>> listZones(@Valid ZonePressurePageQuery query) {
        return ApiResponse.ok(pressureConfigService.listZoneConfigs(query));
    }

    /** 根据 zoneId 查询单个 DMA 分区压力参数。 */
    @GetMapping("/zone/{zoneId}")
    @RequirePermission("api:pressure:zone-view")
    public ApiResponse<ZonePressureResponse> getZone(@PathVariable Integer zoneId) {
        return ApiResponse.ok(pressureConfigService.getZoneConfig(zoneId));
    }

    /**
     * 查询所有已单独调控过阈值的管段（设备台账），未单独调控的管段不返回。
     * <p>前端按设备台账分页展示，本接口一次性取回覆盖项，两者在页面侧合并。</p>
     */
    @GetMapping("/device/list")
    @RequirePermission("api:pressure:zone-list")
    public ApiResponse<List<DevicePressureResponse>> listDevices() {
        return ApiResponse.ok(pressureConfigService.listDeviceConfigs());
    }

    // ── 修改接口（仅管理员） ──────────────────────────────────

    /** 修改全局压力参数，校验通过后实时写入 config.yml。 */
    @PutMapping("/global")
    @RequirePermission("api:pressure:global-update")
    public ApiResponse<GlobalPressureResponse> updateGlobal(
            @Valid @RequestBody GlobalPressureUpdateRequest request) {
        return ApiResponse.ok(pressureConfigService.updateGlobalConfig(request));
    }

    /** 修改指定分区压力上下限，校验通过后实时写入 config.yml。 */
    @PutMapping("/zone/{zoneId}")
    @RequirePermission("api:pressure:zone-update")
    public ApiResponse<ZonePressureResponse> updateZone(
            @PathVariable Integer zoneId,
            @Valid @RequestBody ZonePressureUpdateRequest request) {
        return ApiResponse.ok(pressureConfigService.updateZoneConfig(zoneId, request));
    }

    /** 切换分区参数启用/禁用状态，状态变更持久化至 config.yml。 */
    @PutMapping("/status/{zoneId}")
    @RequirePermission("api:pressure:status-update")
    public ApiResponse<ZonePressureResponse> updateStatus(
            @PathVariable Integer zoneId,
            @RequestParam Boolean status) {
        return ApiResponse.ok(pressureConfigService.updateZoneStatus(zoneId, status));
    }

    /** 将 config.yml 中全局参数恢复为 default-config.yml 出厂默认值。 */
    @PutMapping("/reset/global")
    @RequirePermission("api:pressure:reset-global")
    public ApiResponse<GlobalPressureResponse> resetGlobal() {
        return ApiResponse.ok(pressureConfigService.resetGlobalConfig());
    }

    /** 将指定分区参数恢复为 default-config.yml 中的分区默认模板。 */
    @PutMapping("/reset/{zoneId}")
    @RequirePermission("api:pressure:reset-zone")
    public ApiResponse<ZonePressureResponse> resetZone(@PathVariable Integer zoneId) {
        return ApiResponse.ok(pressureConfigService.resetZoneConfig(zoneId));
    }

    /** 取消全部管段的独立阈值，统一恢复沿用全局阈值。 */
    @PutMapping("/device/reset")
    @RequirePermission("api:pressure:reset-zone")
    public ApiResponse<Integer> resetAllDevices() {
        return ApiResponse.ok(pressureConfigService.resetAllDeviceConfigs());
    }

    /** 单独调控指定管段的预警上下限，写入 config.yml 的 device-list。 */
    @PutMapping("/device/{bh}")
    @RequirePermission("api:pressure:zone-update")
    public ApiResponse<DevicePressureResponse> updateDevice(
            @PathVariable String bh,
            @Valid @RequestBody DevicePressureUpdateRequest request) {
        return ApiResponse.ok(pressureConfigService.updateDeviceConfig(bh, request));
    }

    /** 切换管段独立阈值启用状态；停用后该管段沿用全局统一阈值。 */
    @PutMapping("/device/status/{bh}")
    @RequirePermission("api:pressure:status-update")
    public ApiResponse<DevicePressureResponse> updateDeviceStatus(
            @PathVariable String bh,
            @RequestParam Boolean status) {
        return ApiResponse.ok(pressureConfigService.updateDeviceStatus(bh, status));
    }

    /** 取消管段的独立阈值，恢复为沿用全局统一阈值。 */
    @PutMapping("/device/reset/{bh}")
    @RequirePermission("api:pressure:reset-zone")
    public ApiResponse<DevicePressureResponse> resetDevice(@PathVariable String bh) {
        return ApiResponse.ok(pressureConfigService.resetDeviceConfig(bh));
    }
}
