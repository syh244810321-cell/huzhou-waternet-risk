package com.waternet.backend.auth.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.dto.request.AssignRoleRequest;
import com.waternet.backend.auth.dto.request.BatchAssignRoleRequest;
import com.waternet.backend.auth.dto.request.ResetPasswordRequest;
import com.waternet.backend.auth.dto.request.UserCreateRequest;
import com.waternet.backend.auth.dto.request.UserUpdateRequest;
import com.waternet.backend.auth.dto.response.UserInfoResponse;
import com.waternet.backend.auth.service.UserManageService;
import com.waternet.backend.common.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户管理接口（仅管理员可操作）。
 */
@RestController
@RequestMapping("/api/users")
@RequiredArgsConstructor
public class UserController {

    private final UserManageService userManageService;

    @GetMapping
    @RequirePermission("api:user:list")
    public ApiResponse<List<UserInfoResponse>> list() {
        return ApiResponse.ok(userManageService.listUsers());
    }

    /** 批量为用户分配同一角色（静态路径须置于 /{id} 之前，避免路径冲突） */
    @PutMapping("/batch-role")
    @RequirePermission("api:user:batch-assign-role")
    public ApiResponse<Void> batchAssignRole(@Valid @RequestBody BatchAssignRoleRequest request) {
        userManageService.batchAssignRole(request);
        return ApiResponse.ok();
    }

    @GetMapping("/{id}")
    @RequirePermission("api:user:view")
    public ApiResponse<UserInfoResponse> get(@PathVariable Integer id) {
        return ApiResponse.ok(userManageService.getUser(id));
    }

    @PostMapping
    @RequirePermission("api:user:create")
    public ApiResponse<UserInfoResponse> create(@Valid @RequestBody UserCreateRequest request) {
        return ApiResponse.ok(userManageService.createUser(request));
    }

    @PutMapping("/{id}")
    @RequirePermission("api:user:update")
    public ApiResponse<UserInfoResponse> update(@PathVariable Integer id,
                                                @Valid @RequestBody UserUpdateRequest request) {
        return ApiResponse.ok(userManageService.updateUser(id, request));
    }

    @DeleteMapping("/{id}")
    @RequirePermission("api:user:delete")
    public ApiResponse<Void> delete(@PathVariable Integer id) {
        userManageService.deleteUser(id);
        return ApiResponse.ok();
    }

    @PostMapping("/{id}/reset-password")
    @RequirePermission("api:user:reset-pwd")
    public ApiResponse<Void> resetPassword(@PathVariable Integer id,
                                           @Valid @RequestBody ResetPasswordRequest request) {
        userManageService.resetPassword(id, request);
        return ApiResponse.ok();
    }

    @PutMapping("/{id}/role")
    @RequirePermission("api:user:assign-role")
    public ApiResponse<Void> assignRole(@PathVariable Integer id,
                                        @Valid @RequestBody AssignRoleRequest request) {
        userManageService.assignRole(id, request);
        return ApiResponse.ok();
    }

}
