package com.waternet.backend.auth.dto.request;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class AssignRoleRequest {

    @NotNull(message = "角色ID不能为空")
    private Short roleId;

    /** 1=即时生效 2=下次登录生效 */
    @NotNull(message = "生效方式不能为空")
    private Short effectMode;
}
