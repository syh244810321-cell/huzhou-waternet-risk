package com.waternet.backend.auth.dto.request;

import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

@Data
public class RolePermissionRequest {

    @NotEmpty(message = "权限ID列表不能为空")
    private List<Integer> permissionIds;
}
