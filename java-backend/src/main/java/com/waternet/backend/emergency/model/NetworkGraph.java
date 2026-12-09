package com.waternet.backend.emergency.model;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 可推演管网图：节点、管段、阀门及邻接关系。
 */
@Data
@Builder
public class NetworkGraph {

    @Builder.Default
    private Map<String, TopologyNode> nodes = new HashMap<>();

    @Builder.Default
    private Map<String, TopologyPipe> pipes = new HashMap<>();

    @Builder.Default
    private Map<Integer, TopologyValve> valves = new HashMap<>();

    public List<TopologyPipe> pipesForZone(Integer zoneId) {
        if (zoneId == null) {
            return new ArrayList<>(pipes.values());
        }
        return pipes.values().stream()
                .filter(p -> zoneId.equals(p.getZoneId()))
                .toList();
    }

    public TopologyPipe findPipe(String fromNode, String toNode) {
        return pipes.values().stream()
                .filter(p -> matchesEndpoints(p, fromNode, toNode))
                .findFirst()
                .orElse(null);
    }

    private boolean matchesEndpoints(TopologyPipe pipe, String from, String to) {
        return (pipe.getFromNode().equalsIgnoreCase(from)
                && pipe.getToNode().equalsIgnoreCase(to))
                || (pipe.getFromNode().equalsIgnoreCase(to)
                && pipe.getToNode().equalsIgnoreCase(from));
    }
}
