package com.waternet.backend.emergency.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 爆管管段输入（节点对标识管段，与演示拓扑中设备节点 ID 对齐）。
 */
@Data
public class BurstPipeDto {

    @NotBlank(message = "起始节点不能为空")
    private String fromNode;

    @NotBlank(message = "终止节点不能为空")
    private String toNode;

    /** 管径 mm，可选，用于抢修优先级展示 */
    private Integer diameterMm;

    /** 优先级 1=最高 */
    private Integer priority;
}
