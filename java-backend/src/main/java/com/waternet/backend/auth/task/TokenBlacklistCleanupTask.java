package com.waternet.backend.auth.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.entity.SysTokenBlacklist;
import com.waternet.backend.auth.mapper.SysTokenBlacklistMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Token 黑名单定时清理：移除已过期的 jti 记录，避免表无限增长。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TokenBlacklistCleanupTask {

    private final SysTokenBlacklistMapper tokenBlacklistMapper;

    /** 每小时清理一次已过期的黑名单条目 */
    @Scheduled(cron = "0 0 * * * *")
    public void cleanupExpiredEntries() {
        int removed = tokenBlacklistMapper.delete(new LambdaQueryWrapper<SysTokenBlacklist>()
                .lt(SysTokenBlacklist::getExpireTime, LocalDateTime.now()));
        if (removed > 0) {
            log.info("已清理过期 Token 黑名单记录 {} 条", removed);
        }
    }
}
