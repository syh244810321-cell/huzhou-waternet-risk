package com.waternet.backend.emergency.service;

import com.waternet.backend.emergency.model.NetworkGraph;
import com.waternet.backend.emergency.model.TopologyNode;
import com.waternet.backend.emergency.model.TopologyPipe;
import com.waternet.backend.emergency.model.TopologyValve;
import com.waternet.backend.iot.config.IotDemoSeedCatalog;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * 演示管网拓扑构建器（管段只连 IN/TA/TB/PA/PB/NO，噪声仪 N1/N2 不参与拓扑）。
 *
 * <p>每个 DMA 分区为树状支管：水源 → 进水表 → 分支末梢表/压力计/噪声仪，
 * 关键分支安装虚拟阀门用于关阀推演。演示数据默认只有湖州水务 1 个分区，
 * 但循环结构保留，仍支持多分区。</p>
 */
@Component
public class DemoTopologyBuilder {

    /**
     * 演示分区：{zoneId, 设备前缀, 分区简称}。
     *
     * <p>当前只有湖州水务单分区（zone 1），管点全部落在演示区中心。</p>
     */
    private static final String[][] ZONE_PREFIX = {
            {"1", "HZ01", "湖州水务"},
    };

    /**
     * 构建演示拓扑（含虚拟阀门）。
     */
    public NetworkGraph build() {
        Map<String, TopologyNode> nodes = new HashMap<>();
        Map<String, TopologyPipe> pipes = new HashMap<>();
        Map<Integer, TopologyValve> valves = new HashMap<>();

        int valveSeq = 100;
        int pipeSeq = 1;

        for (String[] spec : ZONE_PREFIX) {
            int zoneId = Integer.parseInt(spec[0]);
            String prefix = spec[1];
            String zoneLabel = spec[2];
            String src = "SRC-" + zoneId;

            nodes.put(src, TopologyNode.builder()
                    .nodeId(src)
                    .zoneId(zoneId)
                    .source(true)
                    .label(zoneLabel + "水源")
                    .build());

            String inNode = prefix + "-IN";
            addDeviceNode(nodes, inNode, zoneId, prefix + "-IN", zoneLabel + "-进水表");

            int mainValveId = valveSeq++;
            String mainPipeId = "P-" + pipeSeq++;
            pipes.put(mainPipeId, TopologyPipe.builder()
                    .pipeId(mainPipeId)
                    .fromNode(src)
                    .toNode(inNode)
                    .zoneId(zoneId)
                    .diameterMm(300)
                    .valveId(mainValveId)
                    .build());
            valves.put(mainValveId, TopologyValve.builder()
                    .valveId(mainValveId)
                    .pipeId(mainPipeId)
                    .nodeId(inNode)
                    .zoneId(zoneId)
                    .label(zoneLabel + "进水总阀 VAL-" + mainValveId)
                    .build());

            pipeSeq = addBranch(nodes, pipes, valves, zoneId, prefix, zoneLabel, inNode, pipeSeq, valveSeq);
            valveSeq += 2;
        }

        return NetworkGraph.builder()
                .nodes(nodes)
                .pipes(pipes)
                .valves(valves)
                .build();
    }

    private int addBranch(Map<String, TopologyNode> nodes,
                          Map<String, TopologyPipe> pipes,
                          Map<Integer, TopologyValve> valves,
                          int zoneId,
                          String prefix,
                          String zoneLabel,
                          String inNode,
                          int pipeSeq,
                          int valveSeqStart) {
        String ta = prefix + "-TA";
        String tb = prefix + "-TB";
        String pa = prefix + "-PA";
        String pb = prefix + "-PB";
        String no = prefix + "-NO";

        addDeviceNode(nodes, ta, zoneId, ta, zoneLabel + "-末梢表A");
        addDeviceNode(nodes, tb, zoneId, tb, zoneLabel + "-末梢表B");
        addDeviceNode(nodes, pa, zoneId, pa, zoneLabel + "-压力A");
        addDeviceNode(nodes, pb, zoneId, pb, zoneLabel + "-压力B");
        addDeviceNode(nodes, no, zoneId, no, zoneLabel + "-噪声仪");

        int vTa = valveSeqStart;
        int vTb = valveSeqStart + 1;

        pipeSeq = addValvedPipe(pipes, valves, zoneId, zoneLabel, pipeSeq, vTa, inNode, ta, 200, "分支阀A");
        pipeSeq = addValvedPipe(pipes, valves, zoneId, zoneLabel, pipeSeq, vTb, inNode, tb, 200, "分支阀B");
        pipeSeq = addPlainPipe(pipes, zoneId, pipeSeq, inNode, pa, 150);
        pipeSeq = addPlainPipe(pipes, zoneId, pipeSeq, ta, pb, 100);
        pipeSeq = addPlainPipe(pipes, zoneId, pipeSeq, tb, no, 100);
        return pipeSeq;
    }

    private void addDeviceNode(Map<String, TopologyNode> nodes,
                               String nodeId,
                               int zoneId,
                               String deviceId,
                               String label) {
        nodes.put(nodeId, TopologyNode.builder()
                .nodeId(nodeId)
                .zoneId(zoneId)
                .deviceId(deviceId)
                .source(false)
                .label(label)
                .build());
    }

    private int addValvedPipe(Map<String, TopologyPipe> pipes,
                              Map<Integer, TopologyValve> valves,
                              int zoneId,
                              String zoneLabel,
                              int pipeSeq,
                              int valveId,
                              String from,
                              String to,
                              int diameter,
                              String valveSuffix) {
        String pipeId = "P-" + pipeSeq;
        pipes.put(pipeId, TopologyPipe.builder()
                .pipeId(pipeId)
                .fromNode(from)
                .toNode(to)
                .zoneId(zoneId)
                .diameterMm(diameter)
                .valveId(valveId)
                .build());
        valves.put(valveId, TopologyValve.builder()
                .valveId(valveId)
                .pipeId(pipeId)
                .nodeId(to)
                .zoneId(zoneId)
                .label(zoneLabel + "-" + valveSuffix + " VAL-" + valveId)
                .build());
        return pipeSeq + 1;
    }

    private int addPlainPipe(Map<String, TopologyPipe> pipes,
                             int zoneId,
                             int pipeSeq,
                             String from,
                             String to,
                             int diameter) {
        String pipeId = "P-" + pipeSeq;
        pipes.put(pipeId, TopologyPipe.builder()
                .pipeId(pipeId)
                .fromNode(from)
                .toNode(to)
                .zoneId(zoneId)
                .diameterMm(diameter)
                .build());
        return pipeSeq + 1;
    }

    /** 设备 ID → 友好名称（来自演示种子目录） */
    public Map<String, String> deviceNameIndex() {
        Map<String, String> map = new HashMap<>();
        for (IotDemoSeedCatalog.DeviceSpec spec : IotDemoSeedCatalog.DEVICES) {
            map.put(spec.deviceId(), spec.deviceName());
        }
        return map;
    }
}
