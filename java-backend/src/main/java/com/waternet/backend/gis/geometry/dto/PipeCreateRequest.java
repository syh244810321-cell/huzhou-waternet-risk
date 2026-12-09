package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

import java.util.List;

/** 新增管道请求：从锚点管段的一端出发连续绘制折点，落库时拆成多条两点管段。 */
@Data
public class PipeCreateRequest {

    /** 锚点管段的哪一端作为起点："start" | "end"，必填 */
    private String anchorEnd;

    /** 新增折点（不含锚点），按绘制顺序；至少 1 个、最多 100 个 */
    private List<double[]> points;

    /** 材质，为空表示继承锚点管段 */
    private String material;

    /** 管径 mm，为空表示继承锚点管段 */
    private Integer diameterMm;

    /** 压力 MPa，为空表示继承锚点管段 */
    private Double pressureMpa;

    /** 埋深 m，为空表示继承锚点管段 */
    private Double depthM;

    /** 编辑原因，必填 */
    private String reason;
}