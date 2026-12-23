-- U33 商户授权配置状态。部署时先执行并复核迁移，再升级 Admin 和 Merchant。
-- 下方两条 INSERT 适用于已批准仅保留人工授权的全量切换，会同时覆盖缺主档的历史关系。
-- 如需逐户确认混合授权，请仅执行建表部分，再按 20261222_01、02 两个脚本复核和演练，勿叠加全量回填。
-- 执行期间暂停平台授权保存和默认授权写入，防止旧进程写入未被回填的授权。
SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS sys_merchant_grant_state (
    app_id BIGINT NOT NULL COMMENT '商户系统应用主键',
    merchant_id VARCHAR(64) NOT NULL COMMENT '平台商户号',
    admin_managed TINYINT NOT NULL DEFAULT 0 COMMENT '人工覆盖保存状态，1 表示平台已明确保存过菜单和资源授权，0 表示仍由系统默认授权管理',
    PRIMARY KEY (app_id, merchant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商户平台授权配置状态及并发写入锁';

-- ADMIN 授权行和覆盖保存软删除留下的历史行可确认平台明确保存过授权。
INSERT INTO sys_merchant_grant_state (app_id, merchant_id, admin_managed)
SELECT app.id, history.merchant_id, 1
FROM (
    SELECT app_id, merchant_id FROM sys_merchant_menu_grant
    WHERE grant_source = 'ADMIN' OR (deleted = id AND status = 0)
    UNION
    SELECT app_id, merchant_id FROM sys_merchant_permission_grant
    WHERE grant_source = 'ADMIN' OR (deleted = id AND status = 0)
) AS history
JOIN sys_app app ON app.id = history.app_id AND app.app_code = 'MERCHANT' AND app.deleted = 0
ON DUPLICATE KEY UPDATE admin_managed = 1;

-- 首次空保存没有授权行。只有可与实际商户匹配的成功保存日志可以用于回填。
INSERT INTO sys_merchant_grant_state (app_id, merchant_id, admin_managed)
SELECT DISTINCT app.id, merchant.merchant_id, 1
FROM sys_oper_log audit
JOIN base_merchant_info merchant
  ON merchant.merchant_id = SUBSTRING_INDEX(TRIM(TRAILING '/' FROM audit.oper_url), '/', -1)
 AND merchant.deleted = 0
JOIN sys_app app ON app.app_code = 'MERCHANT' AND app.deleted = 0
WHERE audit.system_code = 'ADMIN' AND audit.status = 1 AND audit.request_method = 'POST'
  AND audit.method_name = 'AdminMerchantMenuGrantController.saveGrant'
  AND REGEXP_LIKE(audit.oper_url, '(^|/)admin/merchant-menu-grants/[^/]+/?$', 'c')
ON DUPLICATE KEY UPDATE admin_managed = 1;

-- 核对人工管理总数、当前菜单与资源都为空的数量。日志缺失的历史空保存需依据业务记录核对。
SELECT COUNT(*) AS admin_managed_merchants,
       COALESCE(SUM(NOT EXISTS (
           SELECT 1 FROM sys_merchant_menu_grant menu_grant
           WHERE menu_grant.app_id = state.app_id AND menu_grant.merchant_id = state.merchant_id
             AND menu_grant.grant_source = 'ADMIN' AND menu_grant.status = 1 AND menu_grant.deleted = 0
       ) AND NOT EXISTS (
           SELECT 1 FROM sys_merchant_permission_grant permission_grant
           WHERE permission_grant.app_id = state.app_id AND permission_grant.merchant_id = state.merchant_id
             AND permission_grant.grant_source = 'ADMIN' AND permission_grant.status = 1 AND permission_grant.deleted = 0
       )), 0) AS explicitly_empty_merchants
FROM sys_merchant_grant_state state
WHERE state.admin_managed = 1;
