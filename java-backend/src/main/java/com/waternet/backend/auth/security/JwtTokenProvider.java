package com.waternet.backend.auth.security;

import com.waternet.backend.auth.enums.TokenType;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.config.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;

/**
 * JWT 生成与解析，包含 jti/nonce 防篡改与防重放字段。
 */
@Component
@RequiredArgsConstructor
public class JwtTokenProvider {

    private final JwtProperties jwtProperties;

    public String createAccessToken(Integer userId, String username, Short roleId) {
        Instant now = Instant.now();
        Instant expiry = now.plus(jwtProperties.getAccessTokenExpireHours(), ChronoUnit.HOURS);
        String jti = UUID.randomUUID().toString();
        String nonce = UUID.randomUUID().toString();

        return Jwts.builder()
                .id(jti)
                .subject(String.valueOf(userId))
                .claim("username", username)
                .claim("roleId", roleId)
                .claim("type", TokenType.ACCESS.getValue())
                .claim("nonce", nonce)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey())
                .compact();
    }

    public String createRefreshToken(Integer userId) {
        Instant now = Instant.now();
        Instant expiry = now.plus(jwtProperties.getRefreshTokenExpireDays(), ChronoUnit.DAYS);
        String jti = UUID.randomUUID().toString();

        return Jwts.builder()
                .id(jti)
                .subject(String.valueOf(userId))
                .claim("type", TokenType.REFRESH.getValue())
                .claim("nonce", UUID.randomUUID().toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey())
                .compact();
    }

    public Claims parseClaims(String token) {
        try {
            return Jwts.parser()
                    .verifyWith(signingKey())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        } catch (JwtException ex) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }
    }

    public boolean isAccessToken(Claims claims) {
        return TokenType.ACCESS.getValue().equals(claims.get("type", String.class));
    }

    public boolean isRefreshToken(Claims claims) {
        return TokenType.REFRESH.getValue().equals(claims.get("type", String.class));
    }

    public boolean shouldRenew(Claims claims) {
        Date expiration = claims.getExpiration();
        long remainingMinutes = (expiration.getTime() - System.currentTimeMillis()) / 60000;
        return remainingMinutes > 0 && remainingMinutes <= jwtProperties.getRenewThresholdMinutes();
    }

    private SecretKey signingKey() {
        byte[] keyBytes = jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8);
        return Keys.hmacShaKeyFor(keyBytes);
    }
}
