-- U33 单商户存量混合授权演练，要求已建状态表。禁止同时运行旧版全量回填。
-- 先运行同日 01 预检。暂停授权、角色、目录及商户主档写入，备份该商户两类授权和状态。
-- 专用 MySQL 8 连接设置 @u33_merchant（字符串商户号）、@u33_mode（KEEP_EFFECTIVE 或 ADMIN_ONLY）。
-- 首次 @u33_expected 置 NULL，复核明细、账号有效权限差异和输出的 review_id。二次填入已批准的 review_id。
-- 默认回滚，带有效复核标识的演练可能推进自增序号，应在隔离库进行。正式执行须经批准并在核对结果后一并提交。
-- 批量执行只用一个外层事务，移除单户的事务边界。任一户 matched_review 不为 1 或权限差异不符即回滚，禁用 --force。
-- 已有状态行、缺主档、仅默认授权、缺少任一类人工授权、快照不匹配时拒绝写入，须另行人工核对。
SET NAMES utf8mb4;
SET @u33_old_len = @@SESSION.group_concat_max_len;
SET SESSION group_concat_max_len = 1048576;
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
START TRANSACTION;

SET @u33_app = (SELECT id FROM sys_app WHERE app_code = 'MERCHANT' AND deleted = 0);
SET @u33_mid = (SELECT merchant_id FROM base_merchant_info
                 WHERE merchant_id = CAST(@u33_merchant AS CHAR CHARACTER SET utf8mb4) AND deleted = 0);
-- 与平台保存、默认授权使用同一状态行顺序。尚无行时依靠唯一键间隙锁及最终插入约束。
SET @u33_managed = (SELECT admin_managed FROM sys_merchant_grant_state
                     WHERE app_id = @u33_app AND merchant_id = @u33_mid FOR UPDATE);

CREATE TEMPORARY TABLE u33_reviewed_grant (
    kind VARCHAR(16) NOT NULL COMMENT '授权对象类型，菜单或接口资源',
    grant_id BIGINT NOT NULL COMMENT '授权关系原主键',
    item_id BIGINT NOT NULL COMMENT '目录中的菜单或资源主键',
    source_type VARCHAR(30) NOT NULL COMMENT '存量关系的授权来源',
    enabled TINYINT NOT NULL COMMENT '对应目录项当前是否生效',
    code_value VARCHAR(255) NOT NULL COMMENT '核对使用的权限编码',
    PRIMARY KEY (kind, grant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本连接本次复核的单商户授权快照';

INSERT INTO u33_reviewed_grant (kind, grant_id, item_id, source_type, enabled, code_value)
SELECT 'MENU', g.id, g.menu_id, g.grant_source, m.id IS NOT NULL, COALESCE(m.permission_code, '')
FROM sys_merchant_menu_grant g
LEFT JOIN sys_menu m ON m.id = g.menu_id AND m.app_id = g.app_id AND m.status = 1 AND m.deleted = 0
WHERE g.app_id = @u33_app AND g.merchant_id = @u33_mid AND g.status = 1 AND g.deleted = 0
UNION ALL
SELECT 'PERMISSION', g.id, g.permission_id, g.grant_source, p.id IS NOT NULL, COALESCE(p.permission_code, '')
FROM sys_merchant_permission_grant g
LEFT JOIN sys_permission p ON p.id = g.permission_id AND p.app_id = g.app_id AND p.status = 1 AND p.deleted = 0
WHERE g.app_id = @u33_app AND g.merchant_id = @u33_mid AND g.status = 1 AND g.deleted = 0;

-- 复核标识绑定到环境、商户、策略和每条关系。串被截断时不允许按不完整的清单执行。
SELECT COUNT(*), GROUP_CONCAT(SHA2(JSON_ARRAY(kind, grant_id, item_id, source_type, enabled, code_value), 256)
                              ORDER BY kind, grant_id SEPARATOR ''),
       COUNT(DISTINCT IF(source_type = 'ADMIN' AND enabled = 1, kind, NULL)) = 2
       AND SUM(source_type = 'SYSTEM' AND enabled = 1) > 0
       AND SUM(source_type NOT IN ('ADMIN', 'SYSTEM') OR code_value = '*:*:*') = 0
INTO @u33_count, @u33_rows, @u33_mixed
FROM u33_reviewed_grant;
SET @u33_review = IF(@u33_mixed AND @u33_managed IS NULL AND @u33_mode IN ('KEEP_EFFECTIVE', 'ADMIN_ONLY')
                     AND LENGTH(@u33_rows) = 64 * @u33_count,
                     SHA2(JSON_ARRAY(@@server_uuid, DATABASE(), @u33_app, @u33_mid, @u33_mode, @u33_rows), 256), NULL);
SELECT kind, grant_id, item_id, source_type, enabled, code_value FROM u33_reviewed_grant ORDER BY kind, grant_id;
SELECT @u33_mid AS merchant_id, @u33_mode AS policy, @u33_review AS review_id;
SET @u33_apply = COALESCE(CAST(@u33_expected AS BINARY) = CAST(@u33_review AS BINARY), 0);
SET @u33_keep = @u33_apply AND @u33_mode = 'KEEP_EFFECTIVE';

-- 只接受尚无状态行的商户。保留原 SYSTEM 行的来源和创建记录，按平台保存惯例软删并新建人工关系。
INSERT INTO sys_merchant_grant_state (app_id, merchant_id, admin_managed)
SELECT @u33_app, @u33_mid, 1 WHERE @u33_apply;
UPDATE sys_merchant_menu_grant g
JOIN u33_reviewed_grant r ON r.kind = 'MENU' AND r.grant_id = g.id AND r.item_id = g.menu_id
SET g.status = 0, g.deleted = g.id
WHERE @u33_keep AND r.enabled = 1 AND g.grant_source = 'SYSTEM'
  AND g.app_id = @u33_app AND g.merchant_id = @u33_mid AND g.status = 1 AND g.deleted = 0;
INSERT INTO sys_merchant_menu_grant (app_id, merchant_id, menu_id, grant_source)
SELECT @u33_app, @u33_mid, item_id, 'ADMIN' FROM u33_reviewed_grant
WHERE @u33_keep AND kind = 'MENU' AND source_type = 'SYSTEM' AND enabled = 1;

UPDATE sys_merchant_permission_grant g
JOIN u33_reviewed_grant r ON r.kind = 'PERMISSION' AND r.grant_id = g.id AND r.item_id = g.permission_id
SET g.status = 0, g.deleted = g.id
WHERE @u33_keep AND r.enabled = 1 AND g.grant_source = 'SYSTEM'
  AND g.app_id = @u33_app AND g.merchant_id = @u33_mid AND g.status = 1 AND g.deleted = 0;
INSERT INTO sys_merchant_permission_grant (app_id, merchant_id, permission_id, grant_source)
SELECT @u33_app, @u33_mid, item_id, 'ADMIN' FROM u33_reviewed_grant
WHERE @u33_keep AND kind = 'PERMISSION' AND source_type = 'SYSTEM' AND enabled = 1;

SELECT @u33_apply AS matched_review, @u33_mid AS merchant_id,
       (SELECT COUNT(*) FROM sys_merchant_menu_grant WHERE app_id = @u33_app AND merchant_id = @u33_mid
           AND status = 1 AND deleted = 0 AND grant_source = 'ADMIN') AS admin_menus,
       (SELECT COUNT(*) FROM sys_merchant_permission_grant WHERE app_id = @u33_app AND merchant_id = @u33_mid
           AND status = 1 AND deleted = 0 AND grant_source = 'ADMIN') AS admin_permissions;

DROP TEMPORARY TABLE u33_reviewed_grant;
SET SESSION group_concat_max_len = @u33_old_len;
SET @u33_expected = NULL, @u33_merchant = NULL, @u33_mode = NULL, @u33_mid = NULL, @u33_rows = NULL;
ROLLBACK;
