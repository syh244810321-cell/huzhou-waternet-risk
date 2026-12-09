package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RoleResponse {

    private Short roleId;

    private String roleCode;

    private String roleName;

    private Short parentRoleId;

    private String roleRemark;
}
