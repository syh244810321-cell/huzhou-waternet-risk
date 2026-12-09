package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 已登出 Access Token 黑名单，以 jti 为主键，过期后由定时任务清理。
 */
@Data
@TableName("sys_token_blacklist")
public class SysTokenBlacklist {

    @TableId("jti")
    private String jti;

    private Integer userId;

    private LocalDateTime expireTime;

    private LocalDateTime createTime;
}
