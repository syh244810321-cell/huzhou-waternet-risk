package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

/** 几何回退请求：把管段几何退回到某条修订记录修改前的状态。 */
@Data
public class PipeGeometryRollbackRequest {

    /** 目标修订记录 id（pipe_geom_revision.id） */
    private Long revisionId;

    /** 回退原因，必填 */
    private String reason;
}