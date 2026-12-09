package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * JWT 双令牌响应：Access Token 用于接口鉴权，Refresh Token 用于续期。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TokenResponse {

    private String accessToken;

    private String refreshToken;

    /** Access Token 有效期（秒） */
    private long accessExpiresIn;

    /** Refresh Token 有效期（秒） */
    private long refreshExpiresIn;
}
