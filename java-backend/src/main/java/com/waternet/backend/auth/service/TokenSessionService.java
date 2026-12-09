package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.entity.SysTokenBlacklist;
import com.waternet.backend.auth.entity.SysUserSession;
import com.waternet.backend.auth.mapper.SysTokenBlacklistMapper;
import com.waternet.backend.auth.mapper.SysUserSessionMapper;
import com.waternet.backend.auth.security.JwtTokenProvider;
import com.waternet.backend.auth.util.TokenHashUtil;
import com.waternet.backend.config.JwtProperties;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;

/**
 * 会话与 Token 黑名单管理：单设备登录、登出销毁。
 */
@Service
@RequiredArgsConstructor
public class TokenSessionService {

    private final SysUserSessionMapper userSessionMapper;
    private final SysTokenBlacklistMapper tokenBlacklistMapper;
    private final JwtTokenProvider jwtTokenProvider;
    private final JwtProperties jwtProperties;

    /**
     * 创建新会话，踢掉该用户所有旧设备（单设备登录）。
     */
    @Transactional
    public SysUserSession createSession(Integer userId, String refreshToken, String accessJti,
                                        String deviceId, String loginIp) {
        userSessionMapper.deactivateAllByUserId(userId);

        SysUserSession session = new SysUserSession();
        session.setSessionId(UUID.randomUUID());
        session.setUserId(userId);
        session.setRefreshTokenHash(TokenHashUtil.sha256(refreshToken));
        session.setAccessJti(accessJti);
        session.setDeviceId(deviceId);
        session.setLoginIp(loginIp);
        session.setLoginTime(LocalDateTime.now());
        session.setExpireTime(LocalDateTime.now().plusDays(jwtProperties.getRefreshTokenExpireDays()));
        session.setIsActive(true);
        userSessionMapper.insert(session);
        return session;
    }

    public SysUserSession findActiveSession(Integer userId) {
        return userSessionMapper.selectOne(new LambdaQueryWrapper<SysUserSession>()
                .eq(SysUserSession::getUserId, userId)
                .eq(SysUserSession::getIsActive, true)
                .last("LIMIT 1"));
    }

    public boolean validateRefreshToken(Integer userId, String refreshToken) {
        SysUserSession session = findActiveSession(userId);
        if (session == null || !Boolean.TRUE.equals(session.getIsActive())) {
            return false;
        }
        if (session.getExpireTime().isBefore(LocalDateTime.now())) {
            return false;
        }
        return session.getRefreshTokenHash().equals(TokenHashUtil.sha256(refreshToken));
    }

    @Transactional
    public void blacklistAccessToken(String accessToken, Integer userId) {
        Claims claims = jwtTokenProvider.parseClaims(accessToken);
        SysTokenBlacklist entry = new SysTokenBlacklist();
        entry.setJti(claims.getId());
        entry.setUserId(userId);
        entry.setExpireTime(LocalDateTime.ofInstant(
                claims.getExpiration().toInstant(), ZoneId.systemDefault()));
        entry.setCreateTime(LocalDateTime.now());
        tokenBlacklistMapper.insert(entry);
    }

    @Transactional
    public void logoutCurrent(Integer userId, String accessToken) {
        if (accessToken != null) {
            blacklistAccessToken(accessToken, userId);
        }
        userSessionMapper.deactivateAllByUserId(userId);
    }

    @Transactional
    public void logoutAll(Integer userId, String accessToken) {
        logoutCurrent(userId, accessToken);
    }

    @Transactional
    public void invalidateUserSessions(Integer userId) {
        userSessionMapper.deactivateAllByUserId(userId);
    }

    public void updateAccessJti(Integer userId, String newJti) {
        SysUserSession session = findActiveSession(userId);
        if (session != null) {
            session.setAccessJti(newJti);
            userSessionMapper.updateById(session);
        }
    }
}
