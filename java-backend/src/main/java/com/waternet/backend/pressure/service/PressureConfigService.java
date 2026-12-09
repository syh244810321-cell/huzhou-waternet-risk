package com.waternet.backend.pressure.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.common.PageResult;
import com.waternet.backend.dma.service.DmaQueryService;
import com.waternet.backend.entity.DmaZone;
import com.waternet.backend.mapper.DmaZoneMapper;
import com.waternet.backend.pressure.config.PressureFileProperties;
import com.waternet.backend.pressure.dto.request.DevicePressureUpdateRequest;
import com.waternet.backend.pressure.dto.request.GlobalPressureUpdateRequest;
import com.waternet.backend.pressure.dto.request.ZonePressurePageQuery;
import com.waternet.backend.pressure.dto.request.ZonePressureUpdateRequest;
import com.waternet.backend.pressure.dto.response.DevicePressureResponse;
import com.waternet.backend.pressure.dto.response.GlobalPressureResponse;
import com.waternet.backend.pressure.dto.response.ZonePressureResponse;
import com.waternet.backend.pressure.model.DevicePressureEntry;
import com.waternet.backend.pressure.model.PressureDefaultSnapshot;
import com.waternet.backend.pressure.model.PressureUserSnapshot;
import com.waternet.backend.pressure.model.ZonePressureEntry;
import com.waternet.backend.pressure.util.YamlFileHelper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;

/**
 * 管网压力调度参数配置核心服务。
 *
 * <p>职责：
 * <ol>
 *   <li>启动时加载双 YAML 配置到内存，{@code config.yml} 缺失时自动初始化</li>
 *   <li>提供全局/分区参数的查询、修改、状态切换与一键重置</li>
 *   <li>所有写操作同步持久化至外部 {@code config.yml}，并校验分区合法性与压力值域</li>
 * </ol>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PressureConfigService {

    private static final double PRESSURE_MIN = 0.0;
    private static final double PRESSURE_MAX = 1.6;
    private static final double FLOW_MIN = 0.0;
    private static final double FLOW_MAX = 1000.0;

    private final PressureFileProperties fileProperties;
    private final YamlFileHelper yamlFileHelper;
    private final DmaQueryService dmaQueryService;
    private final DmaZoneMapper zoneMapper;

    /** 出厂默认配置（只读） */
    private PressureDefaultSnapshot defaults;

    /** 用户自定义配置（内存缓存，分区参数使用 ConcurrentHashMap） */
    private PressureUserSnapshot userConfig;

    /** 外部可写配置文件绝对路径 */
    private Path userConfigPath;

    /** 文件写入同步锁，避免并发修改导致 YAML 内容错乱 */
    private final Object writeLock = new Object();

    /**
     * 应用启动后加载配置：优先读取用户配置，缺失或损坏时降级为默认配置并告警。
     */
    @PostConstruct
    public void initialize() {
        defaults = yamlFileHelper.loadDefaultFromClasspath(fileProperties.getDefaultConfigClasspath());
        userConfigPath = Paths.get(fileProperties.getUserConfigFile()).toAbsolutePath().normalize();

        yamlFileHelper.copyTemplateIfAbsent(userConfigPath, fileProperties.getUserConfigTemplateClasspath());

        PressureUserSnapshot loaded = yamlFileHelper.loadUserFromFile(userConfigPath);
        if (loaded == null) {
            log.warn("用户配置文件格式损坏或字段缺失，已降级使用 default-config.yml 默认值");
            userConfig = new PressureUserSnapshot();
            persistUserConfig();
        } else {
            userConfig = loaded;
        }
        log.info("压力调度配置加载完成，用户配置文件路径: {}", userConfigPath);
    }

    /** 查询全局压力与流量参数（用户值优先，缺失则兜底默认配置）。 */
    public GlobalPressureResponse getGlobalConfig() {
        return GlobalPressureResponse.builder()
                .globalUpper(effectiveGlobalUpper())
                .globalLower(effectiveGlobalLower())
                .fluctuateTol(effectiveFluctuateTol())
                .globalFlowUpper(effectiveGlobalFlowUpper())
                .globalFlowLower(effectiveGlobalFlowLower())
                .flowFluctuateTol(effectiveFlowFluctuateTol())
                .build();
    }

    /** 查询单个 DMA 分区压力参数，联查分区表校验存在性。 */
    public ZonePressureResponse getZoneConfig(Integer zoneId) {
        DmaZone zone = dmaQueryService.loadZone(zoneId);
        ZonePressureEntry entry = resolveZoneEntry(zoneId);
        return toZoneResponse(zone, entry);
    }

    /**
     * 分页查询全部分区压力参数，自动过滤逻辑删除分区。
     * <p>分页基于 {@code dma_zone} 表，压力参数从内存配置合并读取。</p>
     */
    public PageResult<ZonePressureResponse> listZoneConfigs(ZonePressurePageQuery query) {
        Page<DmaZone> page = zoneMapper.selectPage(
                new Page<>(query.getPageNum(), query.getPageSize()),
                new LambdaQueryWrapper<DmaZone>().orderByAsc(DmaZone::getZoneId));

        List<ZonePressureResponse> records = page.getRecords().stream()
                .map(zone -> toZoneResponse(zone, resolveZoneEntry(zone.getZoneId())))
                .toList();

        return PageResult.<ZonePressureResponse>builder()
                .records(records)
                .total(page.getTotal())
                .page(page.getCurrent())
                .size(page.getSize())
                .build();
    }

    /** 修改全局压力参数并持久化；请求携带流量阈值时一并更新。 */
    public GlobalPressureResponse updateGlobalConfig(GlobalPressureUpdateRequest request) {
        double upper = toDouble(request.getGlobalUpper());
        double lower = toDouble(request.getGlobalLower());
        double tol = toDouble(request.getFluctuateTol());
        validatePressurePair(upper, lower);
        validatePressureValue(tol);

        userConfig.setGlobalUpper(upper);
        userConfig.setGlobalLower(lower);
        userConfig.setFluctuateTol(tol);

        // 流量阈值允许单独提交，未携带时保持原值不动
        if (request.getGlobalFlowUpper() != null || request.getGlobalFlowLower() != null) {
            double flowUpper = request.getGlobalFlowUpper() != null
                    ? toDouble(request.getGlobalFlowUpper()) : effectiveGlobalFlowUpper();
            double flowLower = request.getGlobalFlowLower() != null
                    ? toDouble(request.getGlobalFlowLower()) : effectiveGlobalFlowLower();
            validateFlowPair(flowUpper, flowLower);

            userConfig.setGlobalFlowUpper(flowUpper);
            userConfig.setGlobalFlowLower(flowLower);
        }

        // 流量波动容忍值同样允许单独提交
        if (request.getFlowFluctuateTol() != null) {
            double flowTol = toDouble(request.getFlowFluctuateTol());
            validateFlowValue(flowTol);
            userConfig.setFlowFluctuateTol(flowTol);
        }
        persistUserConfig();

        log.info("全局压力参数已更新: upper={}, lower={}, tol={}, flowUpper={}, flowLower={}, flowTol={}",
                upper, lower, tol, effectiveGlobalFlowUpper(), effectiveGlobalFlowLower(),
                effectiveFlowFluctuateTol());
        return getGlobalConfig();
    }

    /** 修改指定分区压力上下限并持久化。 */
    public ZonePressureResponse updateZoneConfig(Integer zoneId, ZonePressureUpdateRequest request) {
        DmaZone zone = dmaQueryService.loadZone(zoneId);
        double upper = toDouble(request.getZoneUpper());
        double lower = toDouble(request.getZoneLower());
        validatePressurePair(upper, lower);

        ZonePressureEntry entry = userConfig.getZoneList()
                .computeIfAbsent(zoneId, id -> new ZonePressureEntry());
        entry.setZoneUpper(upper);
        entry.setZoneLower(lower);
        if (entry.getZoneStatus() == null) {
            entry.setZoneStatus(defaults.isZoneStatus());
        }
        persistUserConfig();

        log.info("分区 {} 压力参数已更新: upper={}, lower={}", zoneId, upper, lower);
        return toZoneResponse(zone, entry);
    }

    /** 切换分区参数启用/禁用状态并持久化。 */
    public ZonePressureResponse updateZoneStatus(Integer zoneId, boolean status) {
        DmaZone zone = dmaQueryService.loadZone(zoneId);

        ZonePressureEntry entry = userConfig.getZoneList()
                .computeIfAbsent(zoneId, id -> ZonePressureEntry.builder()
                        .zoneUpper(defaults.getZoneUpper())
                        .zoneLower(defaults.getZoneLower())
                        .build());
        entry.setZoneStatus(status);
        persistUserConfig();

        log.info("分区 {} 参数状态已切换为: {}", zoneId, status ? "启用" : "禁用");
        return toZoneResponse(zone, resolveZoneEntry(zoneId));
    }

    /** 将全局参数重置为 default-config.yml 出厂默认值（压力 + 流量）。 */
    public GlobalPressureResponse resetGlobalConfig() {
        userConfig.setGlobalUpper(defaults.getGlobalUpper());
        userConfig.setGlobalLower(defaults.getGlobalLower());
        userConfig.setFluctuateTol(defaults.getFluctuateTol());
        userConfig.setGlobalFlowUpper(defaults.getGlobalFlowUpper());
        userConfig.setGlobalFlowLower(defaults.getGlobalFlowLower());
        userConfig.setFlowFluctuateTol(defaults.getFlowFluctuateTol());
        persistUserConfig();

        log.info("全局压力与流量参数已重置为出厂默认值");
        return getGlobalConfig();
    }

    /** 将指定分区参数重置为 default-config.yml 中的分区默认模板。 */
    public ZonePressureResponse resetZoneConfig(Integer zoneId) {
        DmaZone zone = dmaQueryService.loadZone(zoneId);

        ZonePressureEntry entry = ZonePressureEntry.builder()
                .zoneUpper(defaults.getZoneUpper())
                .zoneLower(defaults.getZoneLower())
                .zoneStatus(defaults.isZoneStatus())
                .build();
        userConfig.getZoneList().put(zoneId, entry);
        persistUserConfig();

        log.info("分区 {} 压力参数已重置为出厂默认值", zoneId);
        return toZoneResponse(zone, entry);
    }

    // ── 管段（设备台账）预警阈值单独调控 ─────────────────────

    /**
     * 查询所有"单独调控"过的管段阈值，按管段编号排序。
     * <p>未单独调控的管段不在返回列表中，由前端按全局统一阈值展示。</p>
     */
    public List<DevicePressureResponse> listDeviceConfigs() {
        return userConfig.getDeviceList().keySet().stream()
                .sorted(Comparator.naturalOrder())
                .map(bh -> toDeviceResponse(bh, resolveDeviceEntry(bh)))
                .toList();
    }

    /** 查询单个管段阈值：未单独调控时回填全局统一阈值。 */
    public DevicePressureResponse getDeviceConfig(String bh) {
        String key = normalizeBh(bh);
        return toDeviceResponse(key, resolveDeviceEntry(key));
    }

    /** 单独调控指定管段的预警上下限并持久化；请求携带流量阈值时一并更新。 */
    public DevicePressureResponse updateDeviceConfig(String bh, DevicePressureUpdateRequest request) {
        String key = normalizeBh(bh);
        double upper = toDouble(request.getDeviceUpper());
        double lower = toDouble(request.getDeviceLower());
        validatePressurePair(upper, lower);

        DevicePressureEntry entry = userConfig.getDeviceList()
                .computeIfAbsent(key, k -> new DevicePressureEntry());
        entry.setDeviceUpper(upper);
        entry.setDeviceLower(lower);

        if (request.getDeviceFlowUpper() != null || request.getDeviceFlowLower() != null) {
            double flowUpper = request.getDeviceFlowUpper() != null
                    ? toDouble(request.getDeviceFlowUpper())
                    : (entry.getDeviceFlowUpper() != null ? entry.getDeviceFlowUpper() : effectiveGlobalFlowUpper());
            double flowLower = request.getDeviceFlowLower() != null
                    ? toDouble(request.getDeviceFlowLower())
                    : (entry.getDeviceFlowLower() != null ? entry.getDeviceFlowLower() : effectiveGlobalFlowLower());
            validateFlowPair(flowUpper, flowLower);

            entry.setDeviceFlowUpper(flowUpper);
            entry.setDeviceFlowLower(flowLower);
        }
        if (entry.getDeviceStatus() == null) {
            entry.setDeviceStatus(true);
        }
        persistUserConfig();

        log.info("管段 {} 预警阈值已单独调控: upper={}, lower={}, flowUpper={}, flowLower={}",
                key, upper, lower, entry.getDeviceFlowUpper(), entry.getDeviceFlowLower());
        return toDeviceResponse(key, entry);
    }

    /** 切换管段独立阈值的启用状态并持久化；停用后该管段沿用全局阈值。 */
    public DevicePressureResponse updateDeviceStatus(String bh, boolean status) {
        String key = normalizeBh(bh);

        DevicePressureEntry entry = userConfig.getDeviceList()
                .computeIfAbsent(key, k -> DevicePressureEntry.builder()
                        .deviceUpper(effectiveGlobalUpper())
                        .deviceLower(effectiveGlobalLower())
                        .deviceFlowUpper(effectiveGlobalFlowUpper())
                        .deviceFlowLower(effectiveGlobalFlowLower())
                        .build());
        entry.setDeviceStatus(status);
        persistUserConfig();

        log.info("管段 {} 独立阈值状态已切换为: {}", key, status ? "启用" : "停用");
        return toDeviceResponse(key, resolveDeviceEntry(key));
    }

    /** 取消管段独立阈值，恢复为沿用全局统一阈值。 */
    public DevicePressureResponse resetDeviceConfig(String bh) {
        String key = normalizeBh(bh);
        userConfig.getDeviceList().remove(key);
        persistUserConfig();

        log.info("管段 {} 已取消独立阈值，恢复沿用全局阈值", key);
        return toDeviceResponse(key, resolveDeviceEntry(key));
    }

    /**
     * 一次性取消所有管段的独立阈值，全部恢复沿用全局统一阈值。
     *
     * @return 被取消的管段数量
     */
    public int resetAllDeviceConfigs() {
        int cleared = userConfig.getDeviceList().size();
        if (cleared == 0) {
            return 0;
        }
        userConfig.getDeviceList().clear();
        persistUserConfig();

        log.info("已取消全部 {} 段管段的独立阈值，统一恢复沿用全局阈值", cleared);
        return cleared;
    }

    private String normalizeBh(String bh) {
        return bh == null ? "" : bh.trim();
    }

    /**
     * 合并用户单独调控值与全局统一阈值，未配置字段逐项兜底全局值。
     */
    private DevicePressureEntry resolveDeviceEntry(String bh) {
        DevicePressureEntry userEntry = userConfig.getDeviceList().get(bh);
        return DevicePressureEntry.builder()
                .deviceUpper(userEntry != null && userEntry.getDeviceUpper() != null
                        ? userEntry.getDeviceUpper() : effectiveGlobalUpper())
                .deviceLower(userEntry != null && userEntry.getDeviceLower() != null
                        ? userEntry.getDeviceLower() : effectiveGlobalLower())
                .deviceFlowUpper(userEntry != null && userEntry.getDeviceFlowUpper() != null
                        ? userEntry.getDeviceFlowUpper() : effectiveGlobalFlowUpper())
                .deviceFlowLower(userEntry != null && userEntry.getDeviceFlowLower() != null
                        ? userEntry.getDeviceFlowLower() : effectiveGlobalFlowLower())
                .deviceStatus(userEntry != null && userEntry.getDeviceStatus() != null
                        ? userEntry.getDeviceStatus() : Boolean.TRUE)
                .build();
    }

    private DevicePressureResponse toDeviceResponse(String bh, DevicePressureEntry entry) {
        return DevicePressureResponse.builder()
                .bh(bh)
                .deviceUpper(entry.getDeviceUpper())
                .deviceLower(entry.getDeviceLower())
                .deviceFlowUpper(entry.getDeviceFlowUpper())
                .deviceFlowLower(entry.getDeviceFlowLower())
                .deviceStatus(entry.getDeviceStatus())
                .build();
    }

    // ── 配置合并与持久化 ─────────────────────────────────────

    private void persistUserConfig() {
        synchronized (writeLock) {
            yamlFileHelper.writeUserToFile(userConfigPath, userConfig);
        }
    }

    private double effectiveGlobalUpper() {
        return userConfig.getGlobalUpper() != null ? userConfig.getGlobalUpper() : defaults.getGlobalUpper();
    }

    private double effectiveGlobalLower() {
        return userConfig.getGlobalLower() != null ? userConfig.getGlobalLower() : defaults.getGlobalLower();
    }

    private double effectiveFluctuateTol() {
        return userConfig.getFluctuateTol() != null ? userConfig.getFluctuateTol() : defaults.getFluctuateTol();
    }

    private double effectiveGlobalFlowUpper() {
        return userConfig.getGlobalFlowUpper() != null
                ? userConfig.getGlobalFlowUpper() : defaults.getGlobalFlowUpper();
    }

    private double effectiveGlobalFlowLower() {
        return userConfig.getGlobalFlowLower() != null
                ? userConfig.getGlobalFlowLower() : defaults.getGlobalFlowLower();
    }

    private double effectiveFlowFluctuateTol() {
        return userConfig.getFlowFluctuateTol() != null
                ? userConfig.getFlowFluctuateTol() : defaults.getFlowFluctuateTol();
    }

    /**
     * 合并用户分区配置与默认模板，单字段缺失时逐项兜底。
     */
    private ZonePressureEntry resolveZoneEntry(Integer zoneId) {
        ZonePressureEntry userEntry = userConfig.getZoneList().get(zoneId);
        return ZonePressureEntry.builder()
                .zoneUpper(userEntry != null && userEntry.getZoneUpper() != null
                        ? userEntry.getZoneUpper() : defaults.getZoneUpper())
                .zoneLower(userEntry != null && userEntry.getZoneLower() != null
                        ? userEntry.getZoneLower() : defaults.getZoneLower())
                .zoneStatus(userEntry != null && userEntry.getZoneStatus() != null
                        ? userEntry.getZoneStatus() : defaults.isZoneStatus())
                .build();
    }

    private ZonePressureResponse toZoneResponse(DmaZone zone, ZonePressureEntry entry) {
        return ZonePressureResponse.builder()
                .zoneId(zone.getZoneId())
                .zoneName(zone.getZoneName())
                .zoneUpper(entry.getZoneUpper())
                .zoneLower(entry.getZoneLower())
                .zoneStatus(entry.getZoneStatus())
                .build();
    }

    // ── 校验 ─────────────────────────────────────────────────

    private void validatePressureValue(double value) {
        if (value < PRESSURE_MIN || value > PRESSURE_MAX) {
            throw new BusinessException(ErrorCode.PRESSURE_VALUE_OUT_OF_RANGE);
        }
    }

    private void validatePressurePair(double upper, double lower) {
        validatePressureValue(upper);
        validatePressureValue(lower);
        if (upper <= lower) {
            throw new BusinessException(ErrorCode.PRESSURE_UPPER_LESS_THAN_LOWER);
        }
    }

    private void validateFlowValue(double value) {
        if (value < FLOW_MIN || value > FLOW_MAX) {
            throw new BusinessException(ErrorCode.FLOW_VALUE_OUT_OF_RANGE);
        }
    }

    private void validateFlowPair(double upper, double lower) {
        validateFlowValue(upper);
        validateFlowValue(lower);
        if (upper <= lower) {
            throw new BusinessException(ErrorCode.FLOW_UPPER_LESS_THAN_LOWER);
        }
    }

    private double toDouble(BigDecimal value) {
        return value.doubleValue();
    }
}
