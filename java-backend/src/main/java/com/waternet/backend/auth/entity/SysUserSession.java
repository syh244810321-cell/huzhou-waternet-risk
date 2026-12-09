package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.waternet.backend.common.mybatis.UuidTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 用户登录会话，单用户仅保留一条活跃会话以实现单设备登录管控。
 */
@Data
@TableName("sys_user_session")
public class SysUserSession {

    @TableId("session_id")
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID sessionId;

    private Integer userId;

    private String refreshTokenHash;

    /** 当前活跃 Access Token 的 jti，用于单设备登录校验 */
    private String accessJti;

    private String deviceId;

    private String loginIp;

    private LocalDateTime loginTime;

    private LocalDateTime expireTime;

    private Boolean isActive;
}
