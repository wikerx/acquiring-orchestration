package com.scott.payment.component.db.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.component.db.auth.entity.SysVerifyCodeDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Sys Verify Code Mapper 映射组件，位于 公共组件库，在数据库记录、领域模型、接口 DTO 或渠道协议对象之间转换字段。
 */
public interface SysVerifyCodeMapper extends BaseMapper<SysVerifyCodeDO> {
    /**
     * 锁定验证码记录，将尝试次数校验和一次性消费串行化到同一认证事务。
     *
     * @param id 验证码记录主键
     * @return 当前验证码记录，不存在时返回空
     */
    @Select("SELECT * FROM sys_verify_code WHERE id = #{id} FOR UPDATE")
    SysVerifyCodeDO selectByIdForUpdate(@Param("id") Long id);
}
