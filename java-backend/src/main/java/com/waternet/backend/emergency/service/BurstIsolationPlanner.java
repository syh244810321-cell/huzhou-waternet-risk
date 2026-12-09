package com.waternet.backend.emergency.service;

import com.waternet.backend.emergency.dto.*;
import com.waternet.backend.emergency.model.NetworkGraph;
import com.waternet.backend.emergency.model.TopologyNode;
import com.waternet.backend.emergency.model.TopologyPipe;
import com.waternet.backend.emergency.model.TopologyValve;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 爆管关阀与停水范围推演核心算法。
 *
 * <ol>
 *   <li>标记爆管管段并从有效图移除</li>
 *   <li>自动选取爆点邻域阀门 + 手工阀门 → 关阀</li>
 *   <li>从水源节点 BFS，不可达节点即为停水范围</li>
 *   <li>汇总损坏设备、停水设备、行动建议</li>
 * </ol>
 */
@Component
public class BurstIsolationPlanner {

    public record PlanResult(
            Set<Integer> closedValveIds,
            List<AffectedPipeSegmentDto> affectedSegments,
            List<AffectedDeviceDto> affectedDevices,
            List<OutageScopeDto> outageScopes,
            List<EmergencyActionDto> actionPlan,
            int servedDeviceCount,
            int unservedDeviceCount
    ) {
    }

    /**
     * 执行关阀隔离与停水范围推演。
     */
    public PlanResult plan(NetworkGraph graph,
                          List<BurstPipeDto> burstPipes,
                          List<Integer> manualValveIds,
                          Map<String, String> deviceNames,
                          Map<Integer, String> zoneNames) {
        Set<String> burstKeys = new HashSet<>();
        List<AffectedPipeSegmentDto> burstSegments = new ArrayList<>();
        Set<String> burstNodes = new HashSet<>();

        for (BurstPipeDto burst : burstPipes) {
            TopologyPipe pipe = graph.findPipe(burst.getFromNode(), burst.getToNode());
            String from = burst.getFromNode().trim();
            String to = burst.getToNode().trim();
            burstNodes.add(from.toUpperCase(Locale.ROOT));
            burstNodes.add(to.toUpperCase(Locale.ROOT));
            if (pipe != null) {
                burstKeys.add(pipeKey(pipe.getFromNode(), pipe.getToNode()));
                burstSegments.add(segment(pipe, "BURST"));
            } else {
                burstSegments.add(AffectedPipeSegmentDto.builder()
                        .pipeId("VIRTUAL-BURST")
                        .fromNode(from)
                        .toNode(to)
                        .zoneId(resolveNodeZone(graph, from, to))
                        .status("BURST")
                        .diameterMm(burst.getDiameterMm())
                        .build());
            }
        }

        Set<Integer> closedValves = new LinkedHashSet<>();
        if (manualValveIds != null) {
            manualValveIds.stream()
                    .filter(id -> graph.getValves().containsKey(id))
                    .forEach(closedValves::add);
        }
        closedValves.addAll(autoSelectValves(graph, burstKeys));

        Set<String> blockedPipes = new HashSet<>(burstKeys);
        for (Integer valveId : closedValves) {
            TopologyValve valve = graph.getValves().get(valveId);
            if (valve != null) {
                TopologyPipe pipe = graph.getPipes().get(valve.getPipeId());
                if (pipe != null) {
                    blockedPipes.add(pipeKey(pipe.getFromNode(), pipe.getToNode()));
                }
            }
        }

        Map<String, List<String>> adjacency = buildAdjacency(graph, blockedPipes);
        Set<String> sources = graph.getNodes().values().stream()
                .filter(TopologyNode::isSource)
                .map(TopologyNode::getNodeId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Set<String> reachable = bfsReachable(adjacency, sources);
        Set<String> allNodes = graph.getNodes().keySet();
        Set<String> outageNodes = new HashSet<>(allNodes);
        outageNodes.removeAll(reachable);

        List<AffectedPipeSegmentDto> segments = new ArrayList<>(burstSegments);
        for (TopologyPipe pipe : graph.getPipes().values()) {
            String key = pipeKey(pipe.getFromNode(), pipe.getToNode());
            if (burstKeys.contains(key)) {
                continue;
            }
            boolean fromOut = outageNodes.contains(pipe.getFromNode());
            boolean toOut = outageNodes.contains(pipe.getToNode());
            if (fromOut && toOut) {
                segments.add(segment(pipe, "OUTAGE"));
            } else if (closedValves.contains(pipe.getValveId())) {
                segments.add(segment(pipe, "ISOLATED"));
            }
        }

        List<AffectedDeviceDto> devices = new ArrayList<>();
        for (TopologyNode node : graph.getNodes().values()) {
            if (node.getDeviceId() == null) {
                continue;
            }
            String nodeKey = node.getNodeId();
            boolean onBurst = burstNodes.contains(nodeKey.toUpperCase(Locale.ROOT));
            boolean inOutage = outageNodes.contains(nodeKey);
            if (onBurst) {
                devices.add(deviceDto(node, deviceNames, "DAMAGED"));
            } else if (inOutage) {
                devices.add(deviceDto(node, deviceNames, "OUTAGE"));
            }
        }

        Map<Integer, List<String>> outageByZone = outageNodes.stream()
                .map(graph.getNodes()::get)
                .filter(Objects::nonNull)
                .filter(n -> !n.isSource())
                .collect(Collectors.groupingBy(
                        TopologyNode::getZoneId,
                        Collectors.mapping(TopologyNode::getNodeId, Collectors.toList())));

        List<OutageScopeDto> scopes = outageByZone.entrySet().stream()
                .map(e -> OutageScopeDto.builder()
                        .zoneId(e.getKey())
                        .zoneName(zoneNames.getOrDefault(e.getKey(), "DMA-" + e.getKey()))
                        .outageNodeIds(e.getValue())
                        .build())
                .toList();

        int deviceTotal = (int) graph.getNodes().values().stream()
                .filter(n -> n.getDeviceId() != null)
                .count();
        int unserved = (int) devices.stream()
                .filter(d -> "OUTAGE".equals(d.getStatus()) || "DAMAGED".equals(d.getStatus()))
                .map(AffectedDeviceDto::getDeviceId)
                .distinct()
                .count();
        int served = Math.max(0, deviceTotal - unserved);

        List<EmergencyActionDto> actions = buildActionPlan(closedValves, graph, devices, burstPipes, scopes);

        return new PlanResult(closedValves, segments, devices, scopes, actions, served, unserved);
    }

    /**
     * 自动选阀：只关「隔离爆管所必需」的阀门，而不是把爆点邻域所有阀门全关。
     *
     * <p>旧实现会把爆管两端节点上所有管段的阀门全部关掉 —— 而爆管端点若是 IN，
     * IN 上挂着**水源主阀**，等于顺手切断了整个分区的水源：爆一根末端支管也会
     * 导致全分区停水，关阀清单里还会多出无关阀门。现在改为只关两处：
     * <ol>
     *   <li>爆管管段自身的阀门 —— 隔离下游侧</li>
     *   <li>沿「离水源越来越近」的方向走遇到的**第一个**阀门 —— 隔离上游侧</li>
     * </ol>
     */
    private Set<Integer> autoSelectValves(NetworkGraph graph, Set<String> burstKeys) {
        Set<Integer> selected = new LinkedHashSet<>();
        for (TopologyPipe pipe : graph.getPipes().values()) {
            if (!burstKeys.contains(pipeKey(pipe.getFromNode(), pipe.getToNode()))) {
                continue;
            }
            if (pipe.getValveId() != null) {
                selected.add(pipe.getValveId());
            }
            Integer upstream = nearestUpstreamValve(graph, pipe);
            if (upstream != null) {
                selected.add(upstream);
            }
        }
        return selected;
    }

    /**
     * 从爆管管段出发沿「离水源越来越近」的方向走，返回遇到的第一个阀门。
     * 爆管本身已经不与水源连通时返回 null（此时不需要额外关阀）。
     */
    private Integer nearestUpstreamValve(NetworkGraph graph, TopologyPipe burstPipe) {
        Map<String, Integer> distToSource = bfsDistanceFromSources(graph);
        String from = burstPipe.getFromNode();
        String to = burstPipe.getToNode();
        int dFrom = distToSource.getOrDefault(from, Integer.MAX_VALUE);
        int dTo = distToSource.getOrDefault(to, Integer.MAX_VALUE);
        if (dFrom == Integer.MAX_VALUE && dTo == Integer.MAX_VALUE) {
            return null;
        }
        // 从更靠近水源的那一端出发往上游走
        String node = dFrom <= dTo ? from : to;

        Set<String> visited = new HashSet<>();
        while (node != null && visited.add(node)) {
            String next = null;
            Integer valveOnEdge = null;
            int best = Integer.MAX_VALUE;
            for (TopologyPipe pipe : graph.getPipes().values()) {
                if (pipe.getPipeId().equals(burstPipe.getPipeId())) {
                    continue;
                }
                String other;
                if (pipe.getFromNode().equals(node)) {
                    other = pipe.getToNode();
                } else if (pipe.getToNode().equals(node)) {
                    other = pipe.getFromNode();
                } else {
                    continue;
                }
                int d = distToSource.getOrDefault(other, Integer.MAX_VALUE);
                if (d < best) {
                    best = d;
                    next = other;
                    valveOnEdge = pipe.getValveId();
                }
            }
            if (next == null) {
                return null;
            }
            if (valveOnEdge != null) {
                return valveOnEdge;
            }
            node = next;
        }
        return null;
    }

    /** 从所有水源节点出发的 BFS 跳数，用于判断管段哪一端更靠近水源 */
    private Map<String, Integer> bfsDistanceFromSources(NetworkGraph graph) {
        Map<String, List<String>> adjacency = new HashMap<>();
        for (TopologyPipe pipe : graph.getPipes().values()) {
            adjacency.computeIfAbsent(pipe.getFromNode(), k -> new ArrayList<>()).add(pipe.getToNode());
            adjacency.computeIfAbsent(pipe.getToNode(), k -> new ArrayList<>()).add(pipe.getFromNode());
        }
        Map<String, Integer> dist = new HashMap<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (TopologyNode node : graph.getNodes().values()) {
            if (node.isSource() && !dist.containsKey(node.getNodeId())) {
                dist.put(node.getNodeId(), 0);
                queue.add(node.getNodeId());
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (String next : adjacency.getOrDefault(current, List.of())) {
                if (dist.containsKey(next)) {
                    continue;
                }
                dist.put(next, dist.get(current) + 1);
                queue.add(next);
            }
        }
        return dist;
    }

    private Map<String, List<String>> buildAdjacency(NetworkGraph graph, Set<String> blockedPipes) {
        Map<String, List<String>> adj = new HashMap<>();
        for (TopologyPipe pipe : graph.getPipes().values()) {
            if (blockedPipes.contains(pipeKey(pipe.getFromNode(), pipe.getToNode()))) {
                continue;
            }
            adj.computeIfAbsent(pipe.getFromNode(), k -> new ArrayList<>()).add(pipe.getToNode());
            adj.computeIfAbsent(pipe.getToNode(), k -> new ArrayList<>()).add(pipe.getFromNode());
        }
        return adj;
    }

    private Set<String> bfsReachable(Map<String, List<String>> adjacency, Set<String> sources) {
        Set<String> visited = new LinkedHashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>(sources);
        while (!queue.isEmpty()) {
            String node = queue.poll();
            if (!visited.add(node)) {
                continue;
            }
            List<String> neighbors = adjacency.getOrDefault(node, List.of());
            for (String next : neighbors) {
                if (!visited.contains(next)) {
                    queue.add(next);
                }
            }
        }
        return visited;
    }

    private AffectedPipeSegmentDto segment(TopologyPipe pipe, String status) {
        return AffectedPipeSegmentDto.builder()
                .pipeId(pipe.getPipeId())
                .fromNode(pipe.getFromNode())
                .toNode(pipe.getToNode())
                .zoneId(pipe.getZoneId())
                .status(status)
                .diameterMm(pipe.getDiameterMm())
                .build();
    }

    private AffectedDeviceDto deviceDto(TopologyNode node,
                                        Map<String, String> deviceNames,
                                        String status) {
        return AffectedDeviceDto.builder()
                .deviceId(node.getDeviceId())
                .deviceName(deviceNames.getOrDefault(node.getDeviceId(), node.getLabel()))
                .zoneId(node.getZoneId())
                .status(status)
                .build();
    }

    private Integer resolveNodeZone(NetworkGraph graph, String from, String to) {
        TopologyNode n1 = graph.getNodes().get(from);
        if (n1 != null) {
            return n1.getZoneId();
        }
        TopologyNode n2 = graph.getNodes().get(to);
        return n2 != null ? n2.getZoneId() : null;
    }

    private List<EmergencyActionDto> buildActionPlan(Set<Integer> closedValves,
                                                     NetworkGraph graph,
                                                     List<AffectedDeviceDto> devices,
                                                     List<BurstPipeDto> burstPipes,
                                                     List<OutageScopeDto> scopes) {
        List<EmergencyActionDto> actions = new ArrayList<>();
        for (Integer valveId : closedValves) {
            TopologyValve valve = graph.getValves().get(valveId);
            String label = valve != null ? valve.getLabel() : "VAL-" + valveId;
            actions.add(EmergencyActionDto.builder()
                    .actionType("VALVE_CLOSE")
                    .title("关闭阀门 " + label)
                    .detail("自动推荐最优关阀组合，隔离爆管上游并最小化停水范围")
                    .priority(1)
                    .build());
        }
        for (OutageScopeDto scope : scopes) {
            long outageCount = devices.stream()
                    .filter(d -> "OUTAGE".equals(d.getStatus()) && scope.getZoneId().equals(d.getZoneId()))
                    .count();
            if (outageCount > 0) {
                actions.add(EmergencyActionDto.builder()
                        .actionType("OUTAGE_NOTIFY")
                        .title("停水通知：" + scope.getZoneName())
                        .detail("影响节点 " + scope.getOutageNodeIds().size() + " 个、监测设备 "
                                + outageCount + " 台，请推送客服短信与抢修班组")
                        .priority(2)
                        .build());
            }
        }
        for (BurstPipeDto burst : burstPipes) {
            actions.add(EmergencyActionDto.builder()
                    .actionType("REPAIR_PRIORITY")
                    .title("抢修方案：爆管 " + burst.getFromNode() + " → " + burst.getToNode())
                    .detail("管径 "
                            + (burst.getDiameterMm() != null ? burst.getDiameterMm() + "mm" : "未知")
                            + "，建议开挖更换管段并同步压力复测")
                    .priority(burst.getPriority() != null ? burst.getPriority() : 1)
                    .build());
        }
        return actions;
    }

    private String pipeKey(String a, String b) {
        String x = a.compareTo(b) <= 0 ? a : b;
        String y = a.compareTo(b) <= 0 ? b : a;
        return x + "|" + y;
    }
}
