package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

/** 合并请求：把另一条首尾相接的管段并入当前管段。 */
@Data
public class PipeMergeRequest {

    /** 被并入的管段号（合并后删除） */
    private String absorbPipeNo;

    /** 编辑原因，必填 */
    private String reason;
}