package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

import java.util.List;

/** 新增管道返回的单条管段：一条管段固定为两个端点。 */
@Data
public class PipeCreateSegment {

    private String pipeNo;

    private Long pipeId;

    private double lengthM;

    /** [[lng, lat], [lng, lat]] */
    private List<double[]> coordinates;

    /** 两端点角色：existing_anchor=复用锚点，turn_point=绘制转折点 */
    private List<String> nodeRoles;
}