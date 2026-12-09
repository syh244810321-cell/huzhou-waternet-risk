package com.waternet.backend.risk.disposition.dto;

import lombok.Data;

/**
 * 风险台账行内动作请求（改进设计 D4 / P1-3）。
 *
 * <p>四个动作共用：派单填 {@code assignUserId / dueAt}，核实填 {@code conclusion}，
 * 忽略与改造计划填 {@code remark}。是否必填由服务端按动作校验。</p>
 */
@Data
public class DispositionActionRequest {

    /** 派单处理人（sys_user.user_id） */
    private Integer assignUserId;

    /** 要求完成时间，支持 {@code yyyy-MM-dd HH:mm:ss} 或 ISO-8601；为空时派单默认 7 天 */
    private String dueAt;

    /** 操作说明：忽略风险时为必填原因 */
    private String remark;

    /** 核实结论，核实无风险时必填 */
    private String conclusion;

    /** 处置责任班组，缺省为管网维护班组 */
    private String ownerTeam;

    /** 关注级别 0 普通 / 1 关注 / 2 重点关注 */
    private Integer focusLevel;

    /** 关注原因：repeat_alarm / construction / key_user / single_source / complaint */
    private String focusReason;
}