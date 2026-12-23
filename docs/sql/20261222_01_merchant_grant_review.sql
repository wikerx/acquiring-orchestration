-- U33 部分部署复核。要求已建 sys_merchant_grant_state 表，仅核对仍混有人工及系统授权的商户。
-- 保留现有生效项时只考虑当前启用、未删除的目录项。授权关系数与去重后的账号权限数含义不同。
-- 主档缺失、授权与菜单不一致、通配码、已明确撤空或只有历史日志的商户须逐户核对，禁止批量套用。
SET NAMES utf8mb4;
START TRANSACTION READ ONLY, WITH CONSISTENT SNAPSHOT;

WITH grants_review AS (
    SELECT g.app_id, g.merchant_id, 'MENU' AS kind, g.grant_source,
           m.id IS NOT NULL AS enabled,
           IF(m.menu_type = 'MENU' AND m.visible = 1, 1, 0) AS visible_page,
           0 AS missing_menu
    FROM sys_merchant_menu_grant g
    LEFT JOIN sys_menu m ON m.app_id = g.app_id AND m.id = g.menu_id AND m.status = 1 AND m.deleted = 0
    WHERE g.status = 1 AND g.deleted = 0
    UNION ALL
    SELECT g.app_id, g.merchant_id, 'PERMISSION', g.grant_source, p.id IS NOT NULL, 0,
           IF(p.menu_id > 0 AND m.id IS NULL, 1, 0)
    FROM sys_merchant_permission_grant g
    LEFT JOIN sys_permission p ON p.app_id = g.app_id AND p.id = g.permission_id AND p.status = 1 AND p.deleted = 0
    LEFT JOIN sys_merchant_menu_grant m
      ON m.app_id = g.app_id AND m.merchant_id = g.merchant_id AND m.menu_id = p.menu_id
     AND m.status = 1 AND m.deleted = 0
    WHERE g.status = 1 AND g.deleted = 0
)
SELECT r.merchant_id, IF(b.id IS NULL, 'MISSING', 'PRESENT') AS merchant_profile,
       SUM(r.kind = 'MENU' AND r.grant_source = 'SYSTEM') AS system_menu_rows,
       SUM(r.kind = 'PERMISSION' AND r.grant_source = 'SYSTEM') AS system_permission_rows,
       SUM(r.kind = 'MENU' AND r.grant_source = 'SYSTEM' AND r.enabled) AS active_system_menus,
       SUM(r.kind = 'PERMISSION' AND r.grant_source = 'SYSTEM' AND r.enabled) AS active_system_permissions,
       SUM(r.visible_page) AS current_pages,
       SUM(r.grant_source = 'ADMIN' AND r.visible_page) AS admin_only_pages,
       SUM(r.missing_menu) AS permissions_without_menu_grant
FROM grants_review r
JOIN sys_app a ON a.id = r.app_id AND a.app_code = 'MERCHANT' AND a.deleted = 0
LEFT JOIN base_merchant_info b ON b.merchant_id = r.merchant_id AND b.deleted = 0
LEFT JOIN sys_merchant_grant_state s ON s.app_id = r.app_id AND s.merchant_id = r.merchant_id
WHERE COALESCE(s.admin_managed, 0) = 0
GROUP BY r.app_id, r.merchant_id, b.id
HAVING SUM(r.grant_source = 'ADMIN') > 0 AND SUM(r.grant_source = 'SYSTEM') > 0
ORDER BY r.merchant_id;

COMMIT;
