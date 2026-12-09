package com.waternet.backend.auth.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.dto.request.RolePermissionRequest;
import com.waternet.backend.auth.dto.response.RoleResponse;
import com.waternet.backend.auth.service.RoleManageService;
import com.waternet.backend.common.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 角色管理接口（仅管理员可操作）。
 */
@RestController
@RequestMapping("/api/roles")
@RequiredArgsConstructor
public class RoleController {

    private final RoleManageService roleManageService;

    @GetMapping
    @RequirePermission("api:role:list")
    public ApiResponse<List<RoleResponse>> list() {
        return ApiResponse.ok(roleManageService.listRoles());
    }

    @GetMapping("/{id}/permissions")
    @RequirePermission("api:role:list")
    public ApiResponse<List<Integer>> getPermissions(@PathVariable Short id) {
        return ApiResponse.ok(roleManageService.getRolePermissionIds(id));
    }

    @PutMapping("/{id}/permissions")
    @RequirePermission("api:role:assign-perm")
    public ApiResponse<Void> assignPermissions(@PathVariable Short id,
                                               @Valid @RequestBody RolePermissionRequest request) {
        roleManageService.assignPermissions(id, request);
        return ApiResponse.ok();
    }
}
