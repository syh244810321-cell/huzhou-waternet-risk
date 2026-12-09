package com.waternet.backend.risk.attributes.dto;

import lombok.Data;

import java.util.Map;

/** L1 管段属性修订请求：一次可改多个字段，原因必填。 */
@Data
public class PipeAttrRevisionRequest {

    /** 字段名 → 新值；字段名须在服务端白名单内 */
    private Map<String, Object> changes;

    /** 修订原因，必填 */
    private String reason;

    /** 评估基准年，缺省当前年（与风险总览口径一致） */
    private Integer year;
}