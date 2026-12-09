package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 角色变更审计日志响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RoleChangeLogResponse {

    private Long logId;

    private Integer userId;

    private String username;

    private Short oldRole;

    private String oldRoleName;

    private Short newRole;

    private String newRoleName;

    private Integer operatorId;

    private String operatorName;

    /** 1=即时生效 2=下次登录生效 */
    private Short effectMode;

    private LocalDateTime changeTime;
}
