package com.waternet.backend.pressure.util;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.pressure.model.DevicePressureEntry;
import com.waternet.backend.pressure.model.PressureDefaultSnapshot;
import com.waternet.backend.pressure.model.PressureUserSnapshot;
import com.waternet.backend.pressure.model.ZonePressureEntry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 压力调度 YAML 配置文件读写工具。
 *
 * <p>基于 SnakeYAML 实现 {@code default-config.yml} 只读解析与 {@code config.yml} 动态覆盖写入。
 * 读写失败时抛出 {@link ErrorCode#PRESSURE_CONFIG_IO_ERROR}。</p>
 */
@Slf4j
@Component
public class YamlFileHelper {

    private final ResourceLoader resourceLoader;
    private final Yaml yaml;

    public YamlFileHelper(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);
        this.yaml = new Yaml(options);
    }

    /**
     * 从 classpath 资源加载出厂默认配置。
     *
     * @param classpathLocation 如 {@code classpath:default-config.yml}
     */
    public PressureDefaultSnapshot loadDefaultFromClasspath(String classpathLocation) {
        Resource resource = resourceLoader.getResource(classpathLocation);
        try (InputStream in = resource.getInputStream()) {
            return parseDefaultSnapshot(yaml.load(in));
        } catch (IOException ex) {
            log.error("读取默认配置文件失败: {}", classpathLocation, ex);
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
    }

    /**
     * 从外部文件加载用户配置；文件不存在或解析失败时返回 {@code null}（由调用方降级处理）。
     */
    public PressureUserSnapshot loadUserFromFile(Path filePath) {
        if (!Files.exists(filePath)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(filePath)) {
            return parseUserSnapshot(yaml.load(in));
        } catch (Exception ex) {
            log.warn("用户配置文件读取或解析失败，将降级使用默认配置: {}", filePath, ex);
            return null;
        }
    }

    /**
     * 将用户配置快照覆盖写入外部文件（全量写入 {@code pressure-config} 节点）。
     */
    public void writeUserToFile(Path filePath, PressureUserSnapshot snapshot) {
        try {
            if (filePath.getParent() != null) {
                Files.createDirectories(filePath.getParent());
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put(PressureYamlKeys.ROOT_USER, toUserMap(snapshot));
            try (Writer writer = Files.newBufferedWriter(filePath, StandardCharsets.UTF_8)) {
                yaml.dump(root, writer);
            }
        } catch (IOException ex) {
            log.error("写入用户配置文件失败: {}", filePath, ex);
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
    }

    /**
     * 首次启动时从 classpath 模板复制用户配置文件到外部可写路径。
     */
    public void copyTemplateIfAbsent(Path targetPath, String templateClasspath) {
        if (Files.exists(targetPath)) {
            return;
        }
        Resource template = resourceLoader.getResource(templateClasspath);
        try {
            if (targetPath.getParent() != null) {
                Files.createDirectories(targetPath.getParent());
            }
            try (InputStream in = template.getInputStream()) {
                Files.copy(in, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("用户压力配置文件不存在，已从模板复制至: {}", targetPath.toAbsolutePath());
        } catch (IOException ex) {
            log.error("复制用户配置模板失败: {} -> {}", templateClasspath, targetPath, ex);
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
    }

    /**
     * 创建仅含空 {@code pressure-config} 节点的初始配置文件。
     */
    public void createEmptyUserFile(Path filePath) {
        PressureUserSnapshot empty = new PressureUserSnapshot();
        writeUserToFile(filePath, empty);
        log.info("已创建空的压力用户配置文件: {}", filePath.toAbsolutePath());
    }

    // ── 解析与序列化 ─────────────────────────────────────────

    @SuppressWarnings("unchecked")
    PressureDefaultSnapshot parseDefaultSnapshot(Object raw) {
        if (!(raw instanceof Map<?, ?> root)) {
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
        Object node = root.get(PressureYamlKeys.ROOT_DEFAULT);
        if (!(node instanceof Map<?, ?> section)) {
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
        return PressureDefaultSnapshot.builder()
                .globalUpper(requireDouble(section, PressureYamlKeys.GLOBAL_UPPER))
                .globalLower(requireDouble(section, PressureYamlKeys.GLOBAL_LOWER))
                .fluctuateTol(requireDouble(section, PressureYamlKeys.FLUCTUATE_TOL))
                .globalFlowUpper(requireDouble(section, PressureYamlKeys.GLOBAL_FLOW_UPPER))
                .globalFlowLower(requireDouble(section, PressureYamlKeys.GLOBAL_FLOW_LOWER))
                .flowFluctuateTol(requireDouble(section, PressureYamlKeys.FLOW_FLUCTUATE_TOL))
                .zoneUpper(requireDouble(section, PressureYamlKeys.ZONE_UPPER))
                .zoneLower(requireDouble(section, PressureYamlKeys.ZONE_LOWER))
                .zoneStatus(requireBoolean(section, PressureYamlKeys.ZONE_STATUS))
                .build();
    }

    @SuppressWarnings("unchecked")
    PressureUserSnapshot parseUserSnapshot(Object raw) {
        PressureUserSnapshot snapshot = new PressureUserSnapshot();
        if (!(raw instanceof Map<?, ?> root)) {
            return snapshot;
        }
        Object node = root.get(PressureYamlKeys.ROOT_USER);
        if (!(node instanceof Map<?, ?> section)) {
            return snapshot;
        }

        snapshot.setGlobalUpper(toDouble(section.get(PressureYamlKeys.GLOBAL_UPPER)));
        snapshot.setGlobalLower(toDouble(section.get(PressureYamlKeys.GLOBAL_LOWER)));
        snapshot.setFluctuateTol(toDouble(section.get(PressureYamlKeys.FLUCTUATE_TOL)));
        snapshot.setGlobalFlowUpper(toDouble(section.get(PressureYamlKeys.GLOBAL_FLOW_UPPER)));
        snapshot.setGlobalFlowLower(toDouble(section.get(PressureYamlKeys.GLOBAL_FLOW_LOWER)));
        snapshot.setFlowFluctuateTol(toDouble(section.get(PressureYamlKeys.FLOW_FLUCTUATE_TOL)));

        Object zoneListNode = section.get(PressureYamlKeys.ZONE_LIST);
        if (zoneListNode instanceof Map<?, ?> zoneMap) {
            zoneMap.forEach((key, value) -> {
                if (value instanceof Map<?, ?> zoneSection) {
                    Integer zoneId = Integer.valueOf(String.valueOf(key));
                    snapshot.getZoneList().put(zoneId, parseZoneEntry(zoneSection));
                }
            });
        }

        Object deviceListNode = section.get(PressureYamlKeys.DEVICE_LIST);
        if (deviceListNode instanceof Map<?, ?> deviceMap) {
            deviceMap.forEach((key, value) -> {
                if (value instanceof Map<?, ?> deviceSection) {
                    snapshot.getDeviceList().put(String.valueOf(key), parseDeviceEntry(deviceSection));
                }
            });
        }
        return snapshot;
    }

    private DevicePressureEntry parseDeviceEntry(Map<?, ?> section) {
        return DevicePressureEntry.builder()
                .deviceUpper(toDouble(section.get(PressureYamlKeys.DEVICE_UPPER)))
                .deviceLower(toDouble(section.get(PressureYamlKeys.DEVICE_LOWER)))
                .deviceFlowUpper(toDouble(section.get(PressureYamlKeys.DEVICE_FLOW_UPPER)))
                .deviceFlowLower(toDouble(section.get(PressureYamlKeys.DEVICE_FLOW_LOWER)))
                .deviceStatus(toBoolean(section.get(PressureYamlKeys.DEVICE_STATUS)))
                .build();
    }

    private ZonePressureEntry parseZoneEntry(Map<?, ?> section) {
        return ZonePressureEntry.builder()
                .zoneUpper(toDouble(section.get(PressureYamlKeys.ZONE_UPPER)))
                .zoneLower(toDouble(section.get(PressureYamlKeys.ZONE_LOWER)))
                .zoneStatus(toBoolean(section.get(PressureYamlKeys.ZONE_STATUS)))
                .build();
    }

    private Map<String, Object> toUserMap(PressureUserSnapshot snapshot) {
        Map<String, Object> section = new LinkedHashMap<>();
        putIfNotNull(section, PressureYamlKeys.GLOBAL_UPPER, snapshot.getGlobalUpper());
        putIfNotNull(section, PressureYamlKeys.GLOBAL_LOWER, snapshot.getGlobalLower());
        putIfNotNull(section, PressureYamlKeys.FLUCTUATE_TOL, snapshot.getFluctuateTol());
        putIfNotNull(section, PressureYamlKeys.GLOBAL_FLOW_UPPER, snapshot.getGlobalFlowUpper());
        putIfNotNull(section, PressureYamlKeys.GLOBAL_FLOW_LOWER, snapshot.getGlobalFlowLower());
        putIfNotNull(section, PressureYamlKeys.FLOW_FLUCTUATE_TOL, snapshot.getFlowFluctuateTol());

        if (!snapshot.getZoneList().isEmpty()) {
            Map<String, Object> zoneMap = new LinkedHashMap<>();
            snapshot.getZoneList().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> zoneMap.put(String.valueOf(entry.getKey()), toZoneMap(entry.getValue())));
            section.put(PressureYamlKeys.ZONE_LIST, zoneMap);
        }

        if (!snapshot.getDeviceList().isEmpty()) {
            Map<String, Object> deviceMap = new LinkedHashMap<>();
            snapshot.getDeviceList().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> deviceMap.put(entry.getKey(), toDeviceMap(entry.getValue())));
            section.put(PressureYamlKeys.DEVICE_LIST, deviceMap);
        }
        return section;
    }

    private Map<String, Object> toDeviceMap(DevicePressureEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, PressureYamlKeys.DEVICE_UPPER, entry.getDeviceUpper());
        putIfNotNull(map, PressureYamlKeys.DEVICE_LOWER, entry.getDeviceLower());
        putIfNotNull(map, PressureYamlKeys.DEVICE_FLOW_UPPER, entry.getDeviceFlowUpper());
        putIfNotNull(map, PressureYamlKeys.DEVICE_FLOW_LOWER, entry.getDeviceFlowLower());
        putIfNotNull(map, PressureYamlKeys.DEVICE_STATUS, entry.getDeviceStatus());
        return map;
    }

    private Map<String, Object> toZoneMap(ZonePressureEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, PressureYamlKeys.ZONE_UPPER, entry.getZoneUpper());
        putIfNotNull(map, PressureYamlKeys.ZONE_LOWER, entry.getZoneLower());
        putIfNotNull(map, PressureYamlKeys.ZONE_STATUS, entry.getZoneStatus());
        return map;
    }

    private void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private double requireDouble(Map<?, ?> map, String key) {
        Double value = toDouble(map.get(key));
        if (value == null) {
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
        return value;
    }

    private boolean requireBoolean(Map<?, ?> map, String key) {
        Boolean value = toBoolean(map.get(key));
        if (value == null) {
            throw new BusinessException(ErrorCode.PRESSURE_CONFIG_IO_ERROR);
        }
        return value;
    }

    private Double toDouble(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(String.valueOf(value));
    }

    private Boolean toBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }
}
