package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

/** 一键还原地图请求：把全部管段几何/管段清单恢复到基线快照。 */
@Data
public class PipeGeometryResetRequest {

    /** 还原原因，必填 */
    private String reason;
}