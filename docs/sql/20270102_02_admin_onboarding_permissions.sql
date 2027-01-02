-- U14 管理端开户制审分离。使用独立连接执行，遇错回滚并停止，不使用 --force。
-- 沿用商户信息的权限树节点。不授予审核权，不写商户主档和历史审核记录。
SET NAMES utf8mb4;
START TRANSACTION;

SET @u14_app = NULL;
SELECT id INTO @u14_app
FROM sys_app WHERE app_code = 'ADMIN' AND deleted = 0 FOR UPDATE;

SET @u14_menu = (
    SELECT m.id FROM sys_permission p
    JOIN sys_menu m ON m.id = p.menu_id AND m.app_id = p.app_id AND m.deleted = 0
    WHERE p.app_id = @u14_app AND p.permission_code = 'merchant:info:edit' AND p.deleted = 0
);
-- 旧库编辑权限未绑定菜单时，只接受唯一的商户信息菜单。
SET @u14_menu = COALESCE(@u14_menu, (
    SELECT MIN(id) FROM sys_menu
    WHERE app_id = @u14_app AND permission_code = 'merchant:info:list' AND deleted = 0
    HAVING COUNT(*) = 1
));
SET @u14_first = NOT EXISTS (
    SELECT 1 FROM sys_permission
    WHERE app_id = @u14_app AND permission_code = 'merchant:info:submit-review'
);

-- 缺少基础配置或同名权限与目标接口冲突时停止。临时校验表只存在于本连接。
CREATE TEMPORARY TABLE u14_precondition (
    valid TINYINT NOT NULL COMMENT '管理端菜单及权限定义核对结果',
    CONSTRAINT chk_u14_permission_definition CHECK (valid = 1)
) COMMENT = '开户制审分离发布前置检查';
INSERT INTO u14_precondition (valid)
SELECT @u14_app IS NOT NULL AND @u14_menu IS NOT NULL AND NOT EXISTS (
    SELECT 1 FROM sys_permission
    WHERE app_id = @u14_app AND deleted = 0
      AND permission_code IN ('merchant:info:submit-review', 'merchant:info:review')
      AND NOT (menu_id <=> @u14_menu AND resource_method <=> 'POST'
               AND resource_path <=> CONCAT('/admin/merchants/*/', SUBSTRING_INDEX(permission_code, ':', -1))
               AND permission_type = 'BUTTON')
);
DROP TEMPORARY TABLE u14_precondition;

INSERT INTO sys_permission
    (app_id, menu_id, permission_code, permission_name, permission_type, resource_method, resource_path, status, deleted)
SELECT @u14_app, @u14_menu, target.code, target.label, 'BUTTON', 'POST', target.path, 1, 0
FROM (
    SELECT 'merchant:info:submit-review' AS code, '提交商户开户审核' AS label,
           '/admin/merchants/*/submit-review' AS path
    UNION ALL SELECT 'merchant:info:review', '审核商户开户资料', '/admin/merchants/*/review'
) target
WHERE NOT EXISTS (
    SELECT 1 FROM sys_permission p
    WHERE p.app_id = @u14_app AND p.permission_code = target.code AND p.deleted = 0
);

-- 登录权限合并菜单和资源两种来源。只在首次创建提交权限时继承，重跑不得恢复已撤销的权限。
INSERT INTO sys_role_permission (app_id, role_id, permission_id, deleted)
SELECT @u14_app, r.id, submit_permission.id, 0
FROM sys_role r
JOIN sys_permission submit_permission ON submit_permission.app_id = r.app_id
    AND submit_permission.permission_code = 'merchant:info:submit-review' AND submit_permission.deleted = 0
JOIN (
    SELECT rp.role_id FROM sys_role_permission rp
    JOIN sys_permission p ON p.app_id = rp.app_id AND p.id = rp.permission_id
    WHERE rp.app_id = @u14_app AND rp.deleted = 0 AND p.deleted = 0 AND p.status = 1
      AND p.permission_code = 'merchant:info:edit'
    UNION
    SELECT rm.role_id FROM sys_role_menu rm
    JOIN sys_menu m ON m.app_id = rm.app_id AND m.id = rm.menu_id
    WHERE rm.app_id = @u14_app AND rm.deleted = 0 AND m.deleted = 0 AND m.status = 1
      AND m.permission_code = 'merchant:info:edit'
) editors ON editors.role_id = r.id
WHERE @u14_first = 1 AND r.app_id = @u14_app AND r.deleted = 0;
COMMIT;

-- 首发核对提交角色，审核角色由管理员另行分配。
SELECT p.permission_code, p.status, COUNT(rp.id) AS assigned_roles
FROM sys_permission p
LEFT JOIN sys_role_permission rp ON rp.app_id = p.app_id AND rp.permission_id = p.id AND rp.deleted = 0
WHERE p.app_id = @u14_app AND p.deleted = 0
  AND p.permission_code IN ('merchant:info:submit-review', 'merchant:info:review')
GROUP BY p.permission_code, p.status ORDER BY p.permission_code;
