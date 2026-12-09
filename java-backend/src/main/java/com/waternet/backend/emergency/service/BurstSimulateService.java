package com.waternet.backend.emergency.service;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.dma.dto.response.DmaZoneResponse;
import com.waternet.backend.dma.service.DmaQueryService;
import com.waternet.backend.emergency.config.EmergencyProperties;
import com.waternet.backend.emergency.dto.BurstPipeDto;
import com.waternet.backend.emergency.dto.BurstSimulateRequest;
import com.waternet.backend.emergency.dto.BurstSimulateResponse;
import com.waternet.backend.emergency.dto.OutageNotifyDto;
import com.waternet.backend.emergency.model.NetworkGraph;
import com.waternet.backend.emergency.model.TopologyNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 爆管应急推演编排服务。
 */
@Service
@RequiredArgsConstructor
public class BurstSimulateService {

    private final EmergencyProperties properties;
    private final NetworkTopologyLoader topologyLoader;
    private final BurstIsolationPlanner isolationPlanner;
    private final DemoTopologyBuilder demoTopologyBuilder;
    private final DmaQueryService dmaQueryService;

    public BurstSimulateResponse simulate(BurstSimulateRequest request) {
        if (request.getBurstPipes().size() > properties.getMaxBurstPipes()) {
            throw new BusinessException(ErrorCode.EMERGENCY_BURST_LIMIT_EXCEEDED);
        }

        if (request.getZoneId() != null) {
            dmaQueryService.loadZone(request.getZoneId());
        }

        NetworkGraph graph = topologyLoader.load(request.getZoneId());
        validateBurstNodes(graph, request.getBurstPipes());

        Map<String, String> deviceNames = demoTopologyBuilder.deviceNameIndex();
        Map<Integer, String> zoneNames = dmaQueryService.listAllZones().stream()
                .collect(Collectors.toMap(DmaZoneResponse::getZoneId, DmaZoneResponse::getZoneName, (a, b) -> a));

        BurstIsolationPlanner.PlanResult plan = isolationPlanner.plan(
                graph,
                request.getBurstPipes(),
                request.getManualValveIds(),
                deviceNames,
                zoneNames);

        List<String> valveLabels = plan.closedValveIds().stream()
                .map(id -> graph.getValves().get(id))
                .filter(v -> v != null)
                .map(v -> v.getLabel())
                .toList();

        String remark = StringUtils.hasText(request.getScenarioNote())
                ? request.getScenarioNote()
                : "推演完成：关阀 " + plan.closedValveIds().size() + " 处，停水设备 "
                + plan.unservedDeviceCount() + " 台";

        return BurstSimulateResponse.builder()
                .burstCount(request.getBurstPipes().size())
                .valveCloseCount(plan.closedValveIds().size())
                .affectedPipeCount(plan.affectedSegments().size())
                .affectedDeviceCount(plan.affectedDevices().size())
                .servedDeviceCount(plan.servedDeviceCount())
                .unservedDeviceCount(plan.unservedDeviceCount())
                .closedValveIds(plan.closedValveIds().stream().toList())
                .closedValveLabels(valveLabels)
                .affectedSegments(plan.affectedSegments())
                .affectedDevices(plan.affectedDevices())
                .outageScopes(plan.outageScopes())
                .actionPlan(plan.actionPlan())
                .outageNotifications(buildOutageNotifications(plan, deviceNames))
                .remark(remark)
                .build();
    }

    private List<OutageNotifyDto> buildOutageNotifications(BurstIsolationPlanner.PlanResult plan,
                                                         Map<String, String> deviceNames) {
        return plan.outageScopes().stream()
                .map(scope -> {
                    List<String> affected = plan.affectedDevices().stream()
                            .filter(d -> "OUTAGE".equals(d.getStatus()) && scope.getZoneId().equals(d.getZoneId()))
                            .map(d -> deviceNames.getOrDefault(d.getDeviceId(), d.getDeviceName()))
                            .distinct()
                            .toList();
                    String area = scope.getZoneName() + " 停水节点 "
                            + scope.getOutageNodeIds().size() + " 个";
                    return OutageNotifyDto.builder()
                            .zoneId(scope.getZoneId())
                            .zoneName(scope.getZoneName())
                            .affectedArea(area)
                            .affectedDevices(affected)
                            .notifyMessage("【停水通告】" + scope.getZoneName() + " 因爆管抢修，"
                                    + affected.size() + " 个监测点所在片区将临时停水，请提前储水并关注恢复通知。")
                            .priority(2)
                            .build();
                })
                .filter(n -> !n.getAffectedDevices().isEmpty())
                .toList();
    }

    private void validateBurstNodes(NetworkGraph graph, List<BurstPipeDto> burstPipes) {
        for (BurstPipeDto burst : burstPipes) {
            if (!nodeExistsIgnoreCase(graph, burst.getFromNode())) {
                throw new BusinessException(ErrorCode.EMERGENCY_NODE_NOT_FOUND,
                        "起始节点不存在: " + burst.getFromNode());
            }
            if (!nodeExistsIgnoreCase(graph, burst.getToNode())) {
                throw new BusinessException(ErrorCode.EMERGENCY_NODE_NOT_FOUND,
                        "终止节点不存在: " + burst.getToNode());
            }
        }
    }

    private boolean nodeExistsIgnoreCase(NetworkGraph graph, String nodeId) {
        if (graph.getNodes().containsKey(nodeId)) {
            return true;
        }
        for (TopologyNode node : graph.getNodes().values()) {
            if (node.getNodeId().equalsIgnoreCase(nodeId)) {
                return true;
            }
        }
        return false;
    }
}
