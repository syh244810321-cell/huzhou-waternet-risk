package com.waternet.backend.emergency.model;

import lombok.Builder;
import lombok.Data;

/**
 * 管网拓扑节点（水源、设备挂载点或虚拟枢纽）。
 */
@Data
@Builder
public class TopologyNode {

    private String nodeId;

    private Integer zoneId;

    /** 若节点对应 pipe_device，则为设备 ID */
    private String deviceId;

    private boolean source;

    private String label;
}
