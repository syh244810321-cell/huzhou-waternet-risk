package com.waternet.backend.auth.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.dto.response.PermissionTreeNode;
import com.waternet.backend.auth.service.PermissionManageService;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 权限查询接口，供管理员配置角色权限。
 */
@RestController
@RequestMapping("/api/permissions")
@RequiredArgsConstructor
public class PermissionController {

    private final PermissionManageService permissionManageService;

    @GetMapping
    @RequirePermission("api:perm:list")
    public ApiResponse<List<PermissionTreeNode>> list() {
        return ApiResponse.ok(permissionManageService.listAllPermissions());
    }
}
