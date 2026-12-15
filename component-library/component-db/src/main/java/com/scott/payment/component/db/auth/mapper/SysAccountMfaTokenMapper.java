package com.scott.payment.component.db.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.component.db.auth.entity.SysAccountMfaTokenDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 系统账号 MFA 短期票据 Mapper，位于 component-db 数据访问层；只负责二阶段登录票据的哈希化持久化访问。
 */
public interface SysAccountMfaTokenMapper extends BaseMapper<SysAccountMfaTokenDO> {
    /**
     * 在账号凭据变更或新挑战签发的事务内使该账号尚未使用的登录票据失效。
     *
     * @param appId 账号所属应用
     * @param accountId 凭据变更或签发挑战的账号
     * @param now 失效时间
     * @return 本次失效的票据数
     */
    @Update("""
            UPDATE sys_account_mfa_token
            SET used = 1, used_at = #{now}, updated_at = #{now}
            WHERE app_id = #{appId} AND account_id = #{accountId}
              AND token_type = 'LOGIN_MFA' AND used = 0 AND deleted = 0
            """)
    int revokeLoginTickets(@Param("appId") Long appId, @Param("accountId") Long accountId,
                           @Param("now") LocalDateTime now);

    /** 使用主库条件更新判定唯一消费者，登录票据与操作票据严格隔离。 */
    @Update("""
            UPDATE sys_account_mfa_token
               SET used = 1, used_at = #{now}, updated_at = #{now}
             WHERE app_id = #{appId} AND account_id = #{accountId}
               AND token_type = 'OPERATION_MFA' AND challenge_type = #{action}
               AND token_hash = #{hash} AND expire_at > #{now} AND used = 0 AND deleted = 0
            """)
    int consumeOperation(@Param("appId") Long appId, @Param("accountId") Long accountId,
                         @Param("action") String action, @Param("hash") String hash,
                         @Param("now") LocalDateTime now);
}
