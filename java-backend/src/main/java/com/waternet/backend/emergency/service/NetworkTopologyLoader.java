package com.waternet.backend.emergency.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.emergency.model.NetworkGraph;
import com.waternet.backend.emergency.model.TopologyNode;
import com.waternet.backend.emergency.model.TopologyPipe;
import com.waternet.backend.emergency.model.TopologyValve;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.entity.PipeTopology;
import com.waternet.backend.mapper.PipeDeviceMapper;
import com.waternet.backend.mapper.PipeTopologyMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 管网拓扑加载：优先数据库 pipe_topology，失败或为空时回退演示拓扑。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NetworkTopologyLoader {

    private final PipeTopologyMapper topologyMapper;
    private final PipeDeviceMapper deviceMapper;
    private final DemoTopologyBuilder demoTopologyBuilder;

    /**
     * 加载可推演拓扑图。
     */
    public NetworkGraph load(Integer zoneId) {
        try {
            List<PipeTopology> rows = topologyMapper.selectList(new LambdaQueryWrapper<PipeTopology>()
                    .eq(zoneId != null, PipeTopology::getZoneId, zoneId));
            if (rows != null && !rows.isEmpty()
                    && rows.stream().anyMatch(r -> r.getNodeStart() != null && r.getNodeEnd() != null)) {
                NetworkGraph graph = buildFromDatabase(rows);
                if (!graph.getPipes().isEmpty()) {
                    log.info("已从 pipe_topology 加载拓扑: {} 管段, {} 节点",
                            graph.getPipes().size(), graph.getNodes().size());
                    return zoneId == null ? graph : filterByZone(graph, zoneId);
                }
            }
        } catch (Exception ex) {
            log.warn("加载 pipe_topology 失败，使用演示拓扑: {}", ex.getMessage());
        }

        NetworkGraph graph = demoTopologyBuilder.build();
        return zoneId == null ? graph : filterByZone(graph, zoneId);
    }

    private NetworkGraph buildFromDatabase(List<PipeTopology> rows) {
        NetworkGraph valveReference = demoTopologyBuilder.build();
        Map<String, TopologyNode> nodes = new HashMap<>();
        Map<String, TopologyPipe> pipes = new HashMap<>();
        Map<Integer, TopologyValve> valves = new HashMap<>();

        Set<String> nodeIds = new HashSet<>();
        for (PipeTopology row : rows) {
            if (StringUtils.hasText(row.getNodeStart())) {
                nodeIds.add(row.getNodeStart().trim());
            }
            if (StringUtils.hasText(row.getNodeEnd())) {
                nodeIds.add(row.getNodeEnd().trim());
            }
        }

        Map<String, PipeDevice> deviceById = loadDevices(nodeIds);
        rows.stream()
                .map(PipeTopology::getZoneId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet())
                .forEach(zoneId -> ensureSourceNode(nodes, zoneId));

        for (String nodeId : nodeIds) {
            if (nodes.containsKey(nodeId)) {
                continue;
            }
            PipeDevice device = deviceById.get(nodeId);
            if (nodeId.toUpperCase(Locale.ROOT).startsWith("SRC-")) {
                int sourceZone = parseSourceZone(nodeId, device);
                nodes.put(nodeId, TopologyNode.builder()
                        .nodeId(nodeId)
                        .zoneId(sourceZone)
                        .source(true)
                        .label("水源-" + sourceZone)
                        .build());
            } else if (device != null) {
                nodes.put(nodeId, TopologyNode.builder()
                        .nodeId(nodeId)
                        .zoneId(device.getZoneId())
                        .deviceId(device.getDeviceId())
                        .source(false)
                        .label(StringUtils.hasText(device.getDeviceName())
                                ? device.getDeviceName()
                                : nodeId)
                        .build());
            } else {
                Integer zone = rows.stream()
                        .filter(r -> nodeId.equals(r.getNodeStart()) || nodeId.equals(r.getNodeEnd()))
                        .map(PipeTopology::getZoneId)
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(1);
                nodes.put(nodeId, TopologyNode.builder()
                        .nodeId(nodeId)
                        .zoneId(zone)
                        .source(false)
                        .label(nodeId)
                        .build());
            }
        }

        for (PipeTopology row : rows) {
            if (!StringUtils.hasText(row.getNodeStart()) || !StringUtils.hasText(row.getNodeEnd())) {
                continue;
            }
            String from = row.getNodeStart().trim();
            String to = row.getNodeEnd().trim();
            String pipeId = StringUtils.hasText(row.getPipeNo()) ? row.getPipeNo().trim() : "P-" + row.getPipeId();

            TopologyPipe ref = valveReference.findPipe(from, to);
            Integer valveId = ref != null ? ref.getValveId() : null;

            TopologyPipe pipe = TopologyPipe.builder()
                    .pipeId(pipeId)
                    .fromNode(from)
                    .toNode(to)
                    .zoneId(row.getZoneId())
                    .diameterMm(row.getPipeDiameter())
                    .valveId(valveId)
                    .build();
            pipes.put(pipeId, pipe);

            if (valveId != null) {
                TopologyValve refValve = valveReference.getValves().get(valveId);
                valves.put(valveId, TopologyValve.builder()
                        .valveId(valveId)
                        .pipeId(pipeId)
                        .nodeId(refValve != null ? refValve.getNodeId() : to)
                        .zoneId(row.getZoneId())
                        .label(refValve != null ? refValve.getLabel() : "VAL-" + valveId)
                        .build());
            }
        }

        attachSourcePipes(valveReference, nodes, pipes, valves);
        attachDeviceValves(deviceById, pipes, valves);
        return NetworkGraph.builder()
                .nodes(nodes)
                .pipes(pipes)
                .valves(valves)
                .build();
    }

    /**
     * 补上「水源 → 进水表」管段。
     *
     * <p><b>为什么必须补</b>：{@link EmergencyTopologySeeder} 用
     * {@code isRegisteredDevice()} 过滤掉了 {@code SRC-*}（pipe_topology 的外键要求
     * 节点必须是已注册设备），所以表里**一条水源管段都没有**；而上面的
     * {@link #ensureSourceNode} 只补了水源**节点**、没补连到它的管段。
     * 结果 SRC 成了一个没有任何连边的孤立节点，{@link BurstIsolationPlanner}
     * 从水源做 BFS 一步都走不出去 → 分区内所有设备一律判为停水 →
     * <b>可达性判定完全失效：爆主干和爆末端支管给出同样的结果</b>。
     *
     * <p>管段参数与 {@code DemoTopologyBuilder} 的 mainPipe 对齐（DN300 + 进水总阀），
     * 这样"爆在进水表之后第一段"时能正确推荐关闭进水总阀。
     */
    private void attachSourcePipes(NetworkGraph valveReference,
                                   Map<String, TopologyNode> nodes,
                                   Map<String, TopologyPipe> pipes,
                                   Map<Integer, TopologyValve> valves) {
        for (TopologyNode source : nodes.values().stream().filter(TopologyNode::isSource).toList()) {
            String sourceId = source.getNodeId();
            boolean alreadyLinked = pipes.values().stream().anyMatch(p ->
                    p.getFromNode().equalsIgnoreCase(sourceId)
                            || p.getToNode().equalsIgnoreCase(sourceId));
            if (alreadyLinked) {
                continue;
            }

            // 该分区的进水表：节点号以 -IN 结尾
            TopologyNode inlet = nodes.values().stream()
                    .filter(n -> Objects.equals(n.getZoneId(), source.getZoneId()))
                    .filter(n -> n.getNodeId() != null
                            && n.getNodeId().toUpperCase(Locale.ROOT).endsWith("-IN"))
                    .findFirst()
                    .orElse(null);
            if (inlet == null) {
                log.warn("分区 {} 找不到进水表节点，水源 {} 仍将孤立", source.getZoneId(), sourceId);
                continue;
            }

            // 复用演示拓扑里那条带进水总阀的 mainPipe，保证阀门语义一致
            TopologyPipe reference = valveReference.getPipes().values().stream()
                    .filter(p -> p.getFromNode().equalsIgnoreCase(sourceId)
                            && p.getToNode().equalsIgnoreCase(inlet.getNodeId()))
                    .findFirst()
                    .orElse(null);
            Integer valveId = reference != null ? reference.getValveId() : null;

            String pipeId = "SYN-SRC-" + source.getZoneId();
            pipes.put(pipeId, TopologyPipe.builder()
                    .pipeId(pipeId)
                    .fromNode(sourceId)
                    .toNode(inlet.getNodeId())
                    .zoneId(source.getZoneId())
                    .diameterMm(300)
                    .valveId(valveId)
                    .build());
            if (valveId != null) {
                TopologyValve referenceValve = valveReference.getValves().get(valveId);
                valves.put(valveId, TopologyValve.builder()
                        .valveId(valveId)
                        .pipeId(pipeId)
                        .nodeId(inlet.getNodeId())
                        .zoneId(source.getZoneId())
                        .label(referenceValve != null
                                ? referenceValve.getLabel()
                                : "进水总阀 VAL-" + valveId)
                        .build());
            }
            log.info("已补上水源管段: {} -> {} (zone {}), 阀门 {}",
                    sourceId, inlet.getNodeId(), source.getZoneId(), valveId);
        }
    }

    private Map<String, PipeDevice> loadDevices(Set<String> nodeIds) {
        if (nodeIds.isEmpty()) {
            return Map.of();
        }
        List<PipeDevice> devices = deviceMapper.selectList(new LambdaQueryWrapper<PipeDevice>()
                .in(PipeDevice::getDeviceId, nodeIds)
                .eq(PipeDevice::getIsDelete, false));
        Map<String, PipeDevice> map = new HashMap<>();
        for (PipeDevice device : devices) {
            map.put(device.getDeviceId(), device);
        }
        return map;
    }

    private void ensureSourceNode(Map<String, TopologyNode> nodes, int zoneId) {
        String src = "SRC-" + zoneId;
        if (!nodes.containsKey(src)) {
            nodes.put(src, TopologyNode.builder()
                    .nodeId(src)
                    .zoneId(zoneId)
                    .source(true)
                    .label("水源-" + zoneId)
                    .build());
        }
    }

    private int parseSourceZone(String nodeId, PipeDevice device) {
        if (device != null && device.getZoneId() != null) {
            return device.getZoneId();
        }
        try {
            return Integer.parseInt(nodeId.substring(4));
        } catch (NumberFormatException ex) {
            return 1;
        }
    }

    /**
     * 将 pipe_device 中的电动阀门关联到对应管段（生产拓扑无演示阀门元数据时使用）。
     */
    private void attachDeviceValves(Map<String, PipeDevice> deviceById,
                                    Map<String, TopologyPipe> pipes,
                                    Map<Integer, TopologyValve> valves) {
        for (PipeDevice device : deviceById.values()) {
            if (device.getDeviceType() == null
                    || device.getDeviceType() != DeviceType.MOTORIZED_VALVE.getValue()) {
                continue;
            }
            int valveId = 2000 + Math.abs(device.getDeviceId().hashCode() % 10000);
            for (TopologyPipe pipe : pipes.values()) {
                if (pipe.getValveId() != null) {
                    continue;
                }
                if (pipe.getToNode().equalsIgnoreCase(device.getDeviceId())) {
                    pipe.setValveId(valveId);
                    valves.put(valveId, TopologyValve.builder()
                            .valveId(valveId)
                            .pipeId(pipe.getPipeId())
                            .nodeId(device.getDeviceId())
                            .zoneId(device.getZoneId())
                            .label(StringUtils.hasText(device.getDeviceName())
                                    ? device.getDeviceName()
                                    : device.getDeviceId())
                            .build());
                }
            }
        }
    }

    private NetworkGraph filterByZone(NetworkGraph full, Integer zoneId) {
        Map<String, TopologyNode> nodes = new HashMap<>();
        Map<String, TopologyPipe> pipes = new HashMap<>();
        Map<Integer, TopologyValve> valves = new HashMap<>();
        full.getNodes().values().stream()
                .filter(n -> zoneId.equals(n.getZoneId()))
                .forEach(n -> nodes.put(n.getNodeId(), n));
        full.getPipes().values().stream()
                .filter(p -> zoneId.equals(p.getZoneId()))
                .forEach(p -> pipes.put(p.getPipeId(), p));
        full.getValves().values().stream()
                .filter(v -> zoneId.equals(v.getZoneId()))
                .forEach(v -> valves.put(v.getValveId(), v));
        return NetworkGraph.builder()
                .nodes(nodes)
                .pipes(pipes)
                .valves(valves)
                .build();
    }
}
