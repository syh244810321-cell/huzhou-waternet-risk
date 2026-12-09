package com.waternet.backend.auth.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.dto.response.LoginLogResponse;
import com.waternet.backend.auth.service.LoginLogService;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 登录日志查询接口（管理员审计）。
 */
@RestController
@RequestMapping("/api/login-logs")
@RequiredArgsConstructor
public class LoginLogController {

    private final LoginLogService loginLogService;

    @GetMapping
    @RequirePermission("api:login-log:list")
    public ApiResponse<List<LoginLogResponse>> list(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(loginLogService.listRecent(limit));
    }
}
