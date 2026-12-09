package com.waternet.backend.auth.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class LoginRequest {

    @NotBlank(message = "用户名不能为空")
    @Size(max = 32, message = "用户名长度不能超过32")
    private String username;

    @NotBlank(message = "密码不能为空")
    private String password;

    /** 设备标识，用于单设备登录区分 */
    private String deviceId;
}
