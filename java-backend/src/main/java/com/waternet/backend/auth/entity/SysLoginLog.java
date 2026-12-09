package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户登录日志，记录成功/失败及脱敏后的失败原因。
 */
@Data
@TableName("sys_login_log")
public class SysLoginLog {

    @TableId(value = "log_id", type = IdType.AUTO)
    private Long logId;

    private Integer userId;

    private String userName;

    private String loginIp;

    private LocalDateTime loginTime;

    private Boolean success;

    private String failReason;
}
