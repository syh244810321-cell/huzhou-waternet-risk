package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 登录成功响应，包含双令牌、用户信息与是否须强制改密标识。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LoginResponse {

    private TokenResponse token;

    private UserInfoResponse user;

    /** 是否须强制修改密码 */
    private boolean mustChangePassword;
}
