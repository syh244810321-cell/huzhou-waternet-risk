package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 前端菜单/权限树节点，供路由守卫与按钮显隐使用。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PermissionTreeNode {

    private Integer id;

    private String code;

    private String name;

    private Short type;

    private String routePath;

    private String apiPath;

    @Builder.Default
    private List<PermissionTreeNode> children = new ArrayList<>();
}
