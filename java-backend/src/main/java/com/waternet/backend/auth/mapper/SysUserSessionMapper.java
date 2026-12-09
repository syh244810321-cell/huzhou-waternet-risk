package com.waternet.backend.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.waternet.backend.auth.entity.SysUserSession;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface SysUserSessionMapper extends BaseMapper<SysUserSession> {

    @Update("UPDATE sys_user_session SET is_active = FALSE WHERE user_id = #{userId} AND is_active = TRUE")
    int deactivateAllByUserId(@Param("userId") Integer userId);
}
