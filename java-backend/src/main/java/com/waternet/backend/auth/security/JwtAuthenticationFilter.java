package com.waternet.backend.auth.security;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.entity.SysTokenBlacklist;
import com.waternet.backend.auth.entity.SysUserSession;
import com.waternet.backend.auth.mapper.SysPermissionMapper;
import com.waternet.backend.auth.mapper.SysTokenBlacklistMapper;
import com.waternet.backend.auth.mapper.SysUserSessionMapper;
import com.waternet.backend.auth.service.AuthUserLoader;
import com.waternet.backend.entity.SysUser;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;

/**
 * JWT 认证过滤器：校验 Token 合法性、黑名单、单设备会话，支持活跃续期。
 */
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;
    private final SysTokenBlacklistMapper tokenBlacklistMapper;
    private final SysUserSessionMapper userSessionMapper;
    private final SysPermissionMapper permissionMapper;
    private final AuthUserLoader authUserLoader;

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        String token = resolveToken(request);
        if (StringUtils.hasText(token) && SecurityContextHolder.getContext().getAuthentication() == null) {
            authenticateToken(token, request, response);
        }
        filterChain.doFilter(request, response);
    }

    private void authenticateToken(String token, HttpServletRequest request, HttpServletResponse response) {
        Claims claims = jwtTokenProvider.parseClaims(token);
        if (!jwtTokenProvider.isAccessToken(claims)) {
            return;
        }

        String jti = claims.getId();
        Integer userId = Integer.valueOf(claims.getSubject());

        // 登出黑名单校验
        if (tokenBlacklistMapper.selectById(jti) != null) {
            return;
        }

        // 单设备登录：Access Token jti 须与当前活跃会话一致
        SysUserSession session = userSessionMapper.selectOne(new LambdaQueryWrapper<SysUserSession>()
                .eq(SysUserSession::getUserId, userId)
                .eq(SysUserSession::getIsActive, true)
                .last("LIMIT 1"));
        if (session == null || !session.getAccessJti().equals(jti)) {
            return;
        }

        SysUser user = authUserLoader.loadActiveUser(userId);
        List<String> permissionCodes = permissionMapper.selectPermissionCodesByRole(user.getUserRole());
        UserPrincipal principal = new UserPrincipal(user, new HashSet<>(permissionCodes), jti);

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        // 活跃操作自动续期
        if (jwtTokenProvider.shouldRenew(claims)) {
            String newToken = jwtTokenProvider.createAccessToken(
                    user.getUserId(), user.getUserName(), user.getUserRole());
            Claims newClaims = jwtTokenProvider.parseClaims(newToken);
            session.setAccessJti(newClaims.getId());
            userSessionMapper.updateById(session);
            response.setHeader("X-New-Access-Token", newToken);
        }
    }

    private String resolveToken(HttpServletRequest request) {
        String bearer = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (StringUtils.hasText(bearer) && bearer.startsWith("Bearer ")) {
            return bearer.substring(7);
        }
        return null;
    }
}
