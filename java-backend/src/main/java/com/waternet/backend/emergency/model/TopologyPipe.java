package com.waternet.backend.emergency.model;

import lombok.Builder;
import lombok.Data;

/**
 * 管网管段边。
 */
@Data
@Builder
public class TopologyPipe {

    private String pipeId;

    private String fromNode;

    private String toNode;

    private Integer zoneId;

    private Integer diameterMm;

    /** 管段上安装的阀门 ID；关阀后该管段断流 */
    private Integer valveId;
}
