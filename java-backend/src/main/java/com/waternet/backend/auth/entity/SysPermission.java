package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 系统权限实体，对应 sys_permission 表。
 * permission_type：1=菜单 2=按钮 3=接口 4=数据
 */
@Data
@TableName("sys_permission")
public class SysPermission {

    @TableId(value = "permission_id", type = IdType.AUTO)
    private Integer permissionId;

    private String permissionCode;

    private String permissionName;

    /** 1=菜单 2=按钮 3=接口 4=数据 */
    private Short permissionType;

    private Integer parentId;

    private String routePath;

    private String apiPath;

    private Integer sortOrder;

    @TableLogic
    private Boolean isDelete;
}
