package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

import java.util.List;

/** 拖动顶点后的几何保存请求：坐标数组 + 原因。 */
@Data
public class PipeGeometryUpdateRequest {

    /** [[lng, lat], ...]，至少两个点，WGS84/4490 */
    private List<double[]> coordinates;

    /** 编辑原因，必填 */
    private String reason;
}