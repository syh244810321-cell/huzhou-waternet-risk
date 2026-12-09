package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 系统用户实体，对应 sys_user 表。
 * user_role 关联 sys_role，与 RBAC 模块联动。
 */
@Data
@TableName("sys_user")
public class SysUser {

    @TableId(value = "user_id", type = IdType.AUTO)
    private Integer userId;

    private String userName;

    private String userPwd;

    private Short userRole;

    private String phone;

    private LocalDateTime createTime;

    private Boolean userStatus;

    @TableLogic
    private Boolean isDelete;

    private Short loginErrorCount;

    private LocalDateTime lockEndTime;

    /** 管理员重置密码后，用户首次登录须强制修改 */
    private Boolean mustChangePwd;

    /** 待生效角色，下次登录时应用 */
    private Short pendingRole;
}
