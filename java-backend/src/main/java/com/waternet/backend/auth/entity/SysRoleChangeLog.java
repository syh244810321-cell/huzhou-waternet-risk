package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 角色变更审计日志，记录用户角色调整的操作者与生效方式。
 */
@Data
@TableName("sys_role_change_log")
public class SysRoleChangeLog {

    @TableId(value = "log_id", type = IdType.AUTO)
    private Long logId;

    private Integer userId;

    private Short oldRole;

    private Short newRole;

    private Integer operatorId;

    /** 1=即时生效 2=下次登录生效 */
    private Short effectMode;

    private LocalDateTime changeTime;
}
