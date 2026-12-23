-- 隔离会话测试复用授权状态及唯一约束，保留主库字段语义。

CREATE TABLE `sys_merchant_grant_state` (
    app_id BIGINT NOT NULL COMMENT '商户系统应用主键',
    merchant_id VARCHAR(64) NOT NULL COMMENT '平台商户号',
    admin_managed TINYINT NOT NULL DEFAULT 0 COMMENT '人工覆盖保存状态，1 表示平台已明确保存过菜单和资源授权，0 表示仍由系统默认授权管理',
    PRIMARY KEY (app_id, merchant_id)
) COMMENT '商户平台授权配置状态及并发写入锁';

CREATE TABLE `sys_merchant_menu_grant` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `merchant_id` varchar(64) NOT NULL COMMENT '商户号',
  `app_id` bigint NOT NULL COMMENT '系统应用ID，固定为商户系统',
  `menu_id` bigint NOT NULL COMMENT '菜单ID',
  `grant_source` varchar(30) NOT NULL DEFAULT 'ADMIN' COMMENT '授权来源：ADMIN=平台授权，SYSTEM=系统初始化',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1=启用，0=禁用',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  `created_by` bigint DEFAULT NULL COMMENT '创建人ID',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  `updated_by` bigint DEFAULT NULL COMMENT '更新人ID',
  `deleted` bigint NOT NULL DEFAULT '0' COMMENT '删除标识：0=未删除，非0=删除时间戳或删除批次ID',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_merchant_menu_deleted` (`merchant_id`,`menu_id`,`deleted`)
) COMMENT '商户菜单授权表';

CREATE TABLE `sys_merchant_permission_grant` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `merchant_id` varchar(64) NOT NULL COMMENT '商户号',
  `app_id` bigint NOT NULL COMMENT '系统应用ID，固定为商户系统',
  `permission_id` bigint NOT NULL COMMENT '权限ID',
  `grant_source` varchar(30) NOT NULL DEFAULT 'ADMIN' COMMENT '授权来源：ADMIN=平台授权，SYSTEM=系统初始化',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1=启用，0=禁用',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  `created_by` bigint DEFAULT NULL COMMENT '创建人ID',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  `updated_by` bigint DEFAULT NULL COMMENT '更新人ID',
  `deleted` bigint NOT NULL DEFAULT '0' COMMENT '删除标识：0=未删除，非0=删除时间戳或删除批次ID',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_merchant_permission_deleted` (`merchant_id`,`permission_id`,`deleted`)
) COMMENT '商户权限授权表';
