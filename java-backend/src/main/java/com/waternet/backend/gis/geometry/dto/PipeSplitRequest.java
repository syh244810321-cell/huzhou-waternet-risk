package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

/** 打断请求：按距端点的米数把一条管段拆成两条。 */
@Data
public class PipeSplitRequest {

    /** 打断距离（米），从起点算；fromEnd=true 时从终点算 */
    private Double distanceM;

    /** true 表示 distanceM 从终点（管段末点）向起点量取 */
    private Boolean fromEnd;

    /** true 表示前段（起点侧）使用新管段号，原管段号留给后段（终点侧） */
    private Boolean swapNames;

    /** 新建管段号，必填且不能与现有管段重复 */
    private String newPipeNo;

    /** 编辑原因，必填 */
    private String reason;
}