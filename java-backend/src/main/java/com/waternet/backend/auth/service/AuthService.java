package com.waternet.backend.auth.service;

import com.waternet.backend.auth.dto.request.ChangePasswordRequest;
import com.waternet.backend.auth.dto.request.LoginRequest;
import com.waternet.backend.auth.dto.request.RefreshTokenRequest;
import com.waternet.backend.auth.dto.response.LoginResponse;
import com.waternet.backend.auth.dto.response.TokenResponse;
import com.waternet.backend.auth.dto.response.UserInfoResponse;
import com.waternet.backend.auth.security.JwtTokenProvider;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.auth.util.PasswordValidator;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.config.JwtProperties;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.SysUserMapper;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 登录鉴权核心服务：登录、刷新、登出、改密。
 */
@Service
@RequiredArgsConstructor
public class AuthService {

    private final SysUserMapper sysUserMapper;
    private final AuthUserLoader authUserLoader;
    private final JwtTokenProvider jwtTokenProvider;
    private final JwtProperties jwtProperties;
    private final PasswordEncoder passwordEncoder;
    private final TokenSessionService tokenSessionService;
    private final LoginLogService loginLogService;
    private final RbacService rbacService;

    @Transactional
    public LoginResponse login(LoginRequest request, HttpServletRequest httpRequest) {
        String ip = httpRequest.getRemoteAddr();
        SysUser user;
        try {
            user = authUserLoader.loadByUsername(request.getUsername());
        } catch (BusinessException ex) {
            loginLogService.record(request.getUsername(), null, ip, false, "用户不存在");
            throw new BusinessException(ErrorCode.LOGIN_FAILED);
        }

        // 账号锁定检查
        if (user.getLockEndTime() != null && user.getLockEndTime().isAfter(LocalDateTime.now())) {
            loginLogService.record(user.getUserName(), user.getUserId(), ip, false, "账号锁定中");
            throw new BusinessException(ErrorCode.ACCOUNT_LOCKED);
        }

        if (!Boolean.TRUE.equals(user.getUserStatus())) {
            loginLogService.record(user.getUserName(), user.getUserId(), ip, false, "账号已禁用");
            throw new BusinessException(ErrorCode.LOGIN_FAILED);
        }

        // 密码校验（脱敏：统一返回"用户名或密码错误"）
        if (!passwordEncoder.matches(request.getPassword(), user.getUserPwd())) {
            handleLoginFailure(user, ip);
            throw new BusinessException(ErrorCode.LOGIN_FAILED);
        }

        // 登录成功：重置错误计数，应用待生效角色
        user.setLoginErrorCount((short) 0);
        user.setLockEndTime(null);
        applyPendingRole(user);
        sysUserMapper.updateById(user);

        TokenResponse tokenResponse = issueTokens(user, request.getDeviceId(), ip);
        loginLogService.record(user.getUserName(), user.getUserId(), ip, true, null);

        return LoginResponse.builder()
                .token(tokenResponse)
                .user(rbacService.buildUserInfo(user))
                .mustChangePassword(Boolean.TRUE.equals(user.getMustChangePwd()))
                .build();
    }

    @Transactional
    public TokenResponse refresh(RefreshTokenRequest request) {
        Claims claims = jwtTokenProvider.parseClaims(request.getRefreshToken());
        if (!jwtTokenProvider.isRefreshToken(claims)) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }

        Integer userId = Integer.valueOf(claims.getSubject());
        if (!tokenSessionService.validateRefreshToken(userId, request.getRefreshToken())) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }

        SysUser user = authUserLoader.loadActiveUser(userId);
        String accessToken = jwtTokenProvider.createAccessToken(
                user.getUserId(), user.getUserName(), user.getUserRole());
        Claims accessClaims = jwtTokenProvider.parseClaims(accessToken);
        tokenSessionService.updateAccessJti(userId, accessClaims.getId());

        return TokenResponse.builder()
                .accessToken(accessToken)
                .refreshToken(request.getRefreshToken())
                .accessExpiresIn(jwtProperties.getAccessTokenExpireHours() * 3600L)
                .refreshExpiresIn(jwtProperties.getRefreshTokenExpireDays() * 86400L)
                .build();
    }

    @Transactional
    public void logout(String accessToken) {
        Integer userId = SecurityUtils.currentUserId();
        tokenSessionService.logoutCurrent(userId, accessToken);
    }

    @Transactional
    public void logoutAll(String accessToken) {
        Integer userId = SecurityUtils.currentUserId();
        tokenSessionService.logoutAll(userId, accessToken);
    }

    public UserInfoResponse currentUser() {
        SysUser user = authUserLoader.loadActiveUser(SecurityUtils.currentUserId());
        return rbacService.buildUserInfo(user);
    }

    @Transactional
    public void changePassword(ChangePasswordRequest request) {
        SysUser user = authUserLoader.loadActiveUser(SecurityUtils.currentUserId());

        if (!passwordEncoder.matches(request.getOldPassword(), user.getUserPwd())) {
            throw new BusinessException(ErrorCode.LOGIN_FAILED, "旧密码不正确");
        }
        if (!PasswordValidator.isValid(request.getNewPassword())) {
            throw new BusinessException(ErrorCode.PASSWORD_FORMAT_INVALID);
        }

        user.setUserPwd(passwordEncoder.encode(request.getNewPassword()));
        user.setMustChangePwd(false);
        sysUserMapper.updateById(user);
    }

    private void handleLoginFailure(SysUser user, String ip) {
        short count = (short) (user.getLoginErrorCount() + 1);
        user.setLoginErrorCount(count);
        if (count >= jwtProperties.getMaxLoginAttempts()) {
            user.setLockEndTime(LocalDateTime.now().plusMinutes(jwtProperties.getLockDurationMinutes()));
            user.setLoginErrorCount((short) 0);
            loginLogService.record(user.getUserName(), user.getUserId(), ip, false, "连续失败锁定");
        } else {
            loginLogService.record(user.getUserName(), user.getUserId(), ip, false, "密码错误");
        }
        sysUserMapper.updateById(user);
    }

    private void applyPendingRole(SysUser user) {
        if (user.getPendingRole() != null) {
            user.setUserRole(user.getPendingRole());
            user.setPendingRole(null);
        }
    }

    private TokenResponse issueTokens(SysUser user, String deviceId, String ip) {
        String accessToken = jwtTokenProvider.createAccessToken(
                user.getUserId(), user.getUserName(), user.getUserRole());
        String refreshToken = jwtTokenProvider.createRefreshToken(user.getUserId());
        Claims accessClaims = jwtTokenProvider.parseClaims(accessToken);

        tokenSessionService.createSession(
                user.getUserId(), refreshToken, accessClaims.getId(), deviceId, ip);

        return TokenResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .accessExpiresIn(jwtProperties.getAccessTokenExpireHours() * 3600L)
                .refreshExpiresIn(jwtProperties.getRefreshTokenExpireDays() * 86400L)
                .build();
    }
}
