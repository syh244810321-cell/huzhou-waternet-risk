package com.waternet.backend.emergency.model;

import lombok.Builder;
import lombok.Data;

/**
 * 管网阀门（演示拓扑中的虚拟关断点，可与电动阀设备扩展关联）。
 */
@Data
@Builder
public class TopologyValve {

    private Integer valveId;

    private String pipeId;

    private String nodeId;

    private Integer zoneId;

    private String label;
}
