package com.waternet.backend.auth.dto.request;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 批量为用户分配角色请求（单用户仅绑定一个角色，权限不叠加）。
 */
@Data
public class BatchAssignRoleRequest {

    @NotEmpty(message = "用户ID列表不能为空")
    @Size(max = 100, message = "单次最多为100个用户分配角色")
    private List<Integer> userIds;

    @NotNull(message = "角色ID不能为空")
    private Short roleId;

    /** 1=即时生效 2=下次登录生效，参见 {@link com.waternet.backend.auth.enums.RoleEffectMode} */
    @NotNull(message = "生效方式不能为空")
    private Short effectMode;
}
