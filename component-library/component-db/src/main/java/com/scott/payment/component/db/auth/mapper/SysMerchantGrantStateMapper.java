package com.scott.payment.component.db.auth.mapper;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 保存商户平台授权的配置状态，并一次读取同一已提交版本的状态和授权关系。 */
@Mapper
public interface SysMerchantGrantStateMapper {

    /** 记录管理端覆盖保存。该语句同时锁定当前商户的状态行，直到授权事务结束。 */
    @Insert("""
            INSERT INTO sys_merchant_grant_state (app_id, merchant_id, admin_managed)
            VALUES (#{appId}, #{merchantId}, 1)
            ON DUPLICATE KEY UPDATE admin_managed = 1
            """)
    void markAdminManaged(@Param("appId") Long appId, @Param("merchantId") String merchantId);

    /** 系统初始化默认授权时与人工保存使用同一把行锁，并保留已有的人工配置状态。 */
    @Insert("""
            INSERT INTO sys_merchant_grant_state (app_id, merchant_id, admin_managed)
            VALUES (#{appId}, #{merchantId}, 0)
            ON DUPLICATE KEY UPDATE admin_managed = sys_merchant_grant_state.admin_managed
            """)
    void lockForDefaultGrants(@Param("appId") Long appId, @Param("merchantId") String merchantId);

    /** 在默认授权写事务内当前读，避免等待行锁后使用旧快照。 */
    @Select("""
            SELECT admin_managed
            FROM sys_merchant_grant_state
            WHERE app_id = #{appId} AND merchant_id = #{merchantId}
            FOR UPDATE
            """)
    boolean isAdminManagedForUpdate(@Param("appId") Long appId, @Param("merchantId") String merchantId);

    /** 同一条查询返回管理状态和两类有效授权。人工配置生效后，系统默认授权不得覆盖。 */
    @Select("""
            SELECT 'MANAGED' AS grant_kind, CAST(NULL AS SIGNED) AS resource_id
            FROM sys_merchant_grant_state
            WHERE app_id = #{appId} AND merchant_id = #{merchantId} AND admin_managed = 1
            UNION ALL
            SELECT 'MENU', grant_row.menu_id
            FROM sys_merchant_menu_grant grant_row
            LEFT JOIN sys_merchant_grant_state state
              ON state.app_id = grant_row.app_id AND state.merchant_id = grant_row.merchant_id
            WHERE grant_row.app_id = #{appId} AND grant_row.merchant_id = #{merchantId}
              AND grant_row.status = 1 AND grant_row.deleted = 0
              AND (COALESCE(state.admin_managed, 0) = 0 OR grant_row.grant_source = 'ADMIN')
            UNION ALL
            SELECT 'PERMISSION', grant_row.permission_id
            FROM sys_merchant_permission_grant grant_row
            LEFT JOIN sys_merchant_grant_state state
              ON state.app_id = grant_row.app_id AND state.merchant_id = grant_row.merchant_id
            WHERE grant_row.app_id = #{appId} AND grant_row.merchant_id = #{merchantId}
              AND grant_row.status = 1 AND grant_row.deleted = 0
              AND (COALESCE(state.admin_managed, 0) = 0 OR grant_row.grant_source = 'ADMIN')
            """)
    @ConstructorArgs({
            @Arg(column = "grant_kind", javaType = String.class),
            @Arg(column = "resource_id", javaType = Long.class)
    })
    List<GrantEntry> selectEffectiveGrants(@Param("appId") Long appId, @Param("merchantId") String merchantId);

    /** 授权快照的一项记录，状态行没有资源主键。 */
    record GrantEntry(String kind, Long resourceId) {
    }
}
