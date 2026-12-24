# 支付收单平台文档索引

本文档索引以 `acquiring-orchestration` 后端仓库为主，同时记录与 `acquiring-frontend` 前端仓库协同相关的架构约束。

## 1. 架构设计

* [支付收单平台系统架构说明](architecture/system-architecture.md)：完整系统全景，覆盖 12 个后端服务、三类公共库、三个前端应用、Gateway 路由、同步调用、支付与 Hosted Checkout、渠道回调、MQ/Outbox、清分结算、数据所有权、安全运行模型、当前风险和 V2 演进基线。
* [任务调度与补偿运行说明](architecture/job-scheduling-and-recovery.md)
* [支付收单系统工程约束](architecture/payment-engineering.md)：资金安全、模块边界、状态机、幂等、金额币种、OpenAPI、渠道回调、内部接口和前端限制。
* [Hosted Checkout V1 数据库与状态机设计草案](architecture/hosted-checkout-v1-database-design.md)：自建收银台的会话表、token、支付尝试、事件、安全事件和 MPGS 3DS 状态机设计。
* [ShardingSphere SQL 兼容矩阵](architecture/shardingsphere-sql-compatibility-matrix.md)：动态 Mapper、分片键 SQL、事务、分页、治理和回归证据基线。
* [全系统数据源路由审计与整改基线](architecture/datasource-routing-audit-and-remediation.md)：`@DS` 方法级约束、主从路由、交易逻辑数据源和跨数据源事务风险。
* [收单交易清分落地设计](architecture/transaction-clearing-implementation-design.md)：交易终态触发、费用和保证金计算、清分明细、MQ 幂等、补偿及后续结算边界。
* [商户支持工单双端闭环设计](architecture/merchant-support-ticket-design.md)：单笔/多笔交易、系统功能与对接问题的双端页面、图文附件、处理协作、状态机、时效、通知和验收设计提案。
* [商户支付方式开通与交易能力闭环需求](architecture/merchant-payment-capability-requirements.md)：R1.4 评审稿，含 35 条确认要求、51 项验收场景，补充管理端商户详情能力展示。
* [商户支付方式准入与收银台联动方案](architecture/merchant-payment-capability-design.md)：V1.5 技术设计候选，包含事务和恢复、Job 统一调度及 60 秒验证、环境及灰度证据清单，并补充商户详情收单、代付能力修复及 200045 的验收预期。保留申请明细和授权两张候选业务表。
* [企业级重构路线图](architecture/refactor-roadmap.md)：后续分阶段重构顺序和重点。
* [操作日志后续规划](architecture/operation-log-roadmap.md)：操作日志链路的后续演进方向。

## 2. API 文档

### OpenAPI 商户对接

* [OpenAPI 商户接入文档](api/openapi/openapi-integration-guide.md)
* [OpenAPI 鉴权与加密流程](api/openapi/openapi-security-flow.md)
* [OpenAPI 版本升级规范](api/openapi/openapi-versioning.md)
* [Hosted Checkout V1 接口契约草案](api/openapi/hosted-checkout-api-contract.md)

### 内部接口

* [内部管理系统接口文档](api/internal/internal-admin-api.md)
* [登录注册与权限接口文档](api/internal/internal-auth-api.md)

## 3. 开发规范

* [代码编写规范](standards/coding-standard.md)
* [代码评审规范](standards/code-review.md)
* [已整改功能回归检查](standards/security-regression.md)
* [分支与发布管理规范](standards/git-workflow.md)
* [管理后台开发规范](standards/admin-development-standard.md)
* [公共组件使用说明](standards/component-usage.md)
* [全系统统一唯一标识生成规范](standards/global-id-generation.md)

## 4. 部署配置

* [商户接入密钥保护与迁移手册](deployment/merchant-key-protection.md)（含本机主密钥位置、钥匙串备份和恢复步骤）
* [Nacos 配置说明](deployment/nacos/README.md)
* [ShardingSphere 发布、灰度与回滚手册](deployment/shardingsphere-rollout-rollback-runbook.md)
* [Redis 监控与告警处置手册](deployment/prometheus/redis-monitoring-runbook.md)
* [交易清分影子发布与运行手册](deployment/clearing-rollout-runbook.md)

清分 Prometheus 规则位于 `deployment/prometheus/clearing-alert-rules.yml`，Grafana Dashboard 位于
`deployment/grafana/clearing-dashboard.json`。两者必须与清分运行手册和影子验收 SQL 配套使用。

Nacos 配置样例位于 `docs/deployment/nacos/`，Prometheus 规则位于
`docs/deployment/prometheus/`。

## 5. Redis 专项治理

`redis/` 记录 `REDIS-GOVERNANCE-001` 的技术基线、全量扫描、目标设计和后续整改门禁：

* [Redis 技术版本与扫描基线](redis/01-redis-version-baseline.md)
* [Redis 当前使用清单](redis/02-redis-current-usage-inventory.md)
* [Redis 问题清单](redis/03-redis-problem-list.md)
* [Redis 风险评估](redis/04-redis-risk-assessment.md)
* [Redis 目标设计](redis/05-redis-target-design.md)
* [Redis 数据结构映射](redis/06-redis-data-type-mapping.md)
* [Redis Cache Catalog](redis/07-redis-cache-catalog.md)
* [Redis 分阶段整改计划](redis/08-redis-change-plan.md)
* [Redis 变更报告](redis/09-redis-change-report.md)
* [Redis 测试报告](redis/10-redis-test-report.md)
* [Redis 基础性能报告](redis/11-redis-performance-report.md)
* [Redis 故障演练报告](redis/12-redis-failure-drill-report.md)
* [Redis 专项治理验收报告](redis/13-redis-acceptance-report.md)

阶段 0～8 的代码治理和阶段 9 本地 Redis/Cluster 验证已完成。生产准入仍受真实拓扑、
完整 shadow 周期、监控、容量、故障演练、注释存量和完整回归门禁约束，详见验收报告。

## 6. SQL 脚本

* [ShardingSphere 测试分表退役草案](sql/shardingsphere-test-table-retirement-20260802.sql)
* [ShardingSphere 季度号段修复草案](sql/shardingsphere-auto-increment-repair-20260802.sql)
* [清分数据库完整设计草案](sql/20260825_01_transaction_clearing_schema_draft.sql)
* [清分第三阶段只读前检草案](sql/20260825_02_transaction_clearing_precheck_draft.sql)
* [清分第三阶段兼容字段扩展草案](sql/20260825_03_transaction_clearing_compatibility_draft.sql)
* [清分第三阶段 28 表拓扑草案](sql/20260825_04_transaction_clearing_topology_draft.sql)
* [清分第三阶段发布后核验草案](sql/20260825_05_transaction_clearing_postcheck_draft.sql)
* [清分影子验收只读草案](sql/20260826_06_transaction_clearing_shadow_acceptance_draft.sql)
* [结算 Phase A 固定表结构草案](sql/20260826_01_settlement_phase_a_schema_draft.sql)
* [结算 Phase A 只读前检草案](sql/20260826_02_settlement_phase_a_precheck_draft.sql)
* [结算 Phase A 只读后检草案](sql/20260826_03_settlement_phase_a_postcheck_draft.sql)
* [Admin 清分与结算分页查询索引迁移](sql/20260827_01_admin_clearing_settlement_query_index_migration.sql)
* [结算 P0 一致性增量迁移](sql/20260831_01_settlement_p0_consistency_migration.sql)
* [结算 P0 一致性只读后检](sql/20260831_02_settlement_p0_consistency_postcheck.sql)
* [结算预审 Maker-Checker 增量迁移](sql/20260831_03_settlement_review_maker_checker_migration.sql)
* [结算预审 Maker-Checker 只读后检](sql/20260831_04_settlement_review_maker_checker_postcheck.sql)
* [结算冲正与交易三层投影增量迁移](sql/20260831_05_settlement_reversal_projection_migration.sql)
* [结算冲正与交易三层投影只读后检](sql/20260831_06_settlement_reversal_projection_postcheck.sql)
* [正式结算批次取消审计增量迁移](sql/20260831_07_settlement_cancellation_audit_migration.sql)
* [正式结算批次取消审计只读后检](sql/20260831_08_settlement_cancellation_audit_postcheck.sql)
* [结算系统操作人取消审计约束迁移](sql/20260901_05_settlement_system_operator_cancellation_migration.sql)
* [结算系统操作人取消审计约束只读后检](sql/20260901_06_settlement_system_operator_cancellation_postcheck.sql)

SQL 参考脚本统一放在 `docs/sql/`。

## 7. 历史归档

`archive/reports/` 用于保存一次性扫描报告、历史修复记录和问题分析文档：

* [数据库清理扫描报告](archive/reports/database-cleanup-scan-report.md)
* [菜单权限功能一致性扫描报告](archive/reports/menu-permission-function-consistency-report.md)
* [占位功能与导出实现报告](archive/reports/placeholder-function-and-export-implementation-report.md)
* [RBAC 角色授权树修复报告](archive/reports/rbac-permission-tree-fix-report.md)
* [sys_user 与 sys_account 字段职责分析](archive/reports/sys-user-account-field-analysis.md)
* [系统基础菜单审计报告](archive/reports/system-base-menu-audit.md)
* [系统管理与基础数据菜单修复报告](archive/reports/system-base-menu-repair-report.md)
* [系统菜单树层级修复报告](archive/reports/system-menu-tree-repair-report.md)
* [交易季度分表专项扫描与整改方案](archive/reports/transaction-sharding-scan-and-remediation-report.md)
* [Redis、MQ 与交易链路联动专项扫描及真实交易验收](archive/reports/redis-mq-linkage-scan-2026-08-24.md)

## 8. 前端协作文档

前端仓库 `acquiring-frontend` 独立维护以下文档。

* `PAYMENT_RULES.md`：前端支付业务展示规则。
* `UI_DESIGN_RULES.md`：前端 UI 设计规则。
* `docs/architecture/refactor-roadmap.md`：前端架构收敛路线图。
