# Acquiring Orchestration

跨境收单与支付编排系统，用于沉淀多渠道路由、交易编排、风控协同、清结算对账、幂等与补偿等核心能力。

## 仓库状态

- 主分支：`master`
- 生产分支：`prod`
- 发布标签：`prod-yyyy-mm-dd`
- 远程仓库：`https://github.com/wikerx/acquiring-orchestration.git`
- 工程由 Spring Boot 服务和进程内共享库组成，模块清单以[根 POM](pom.xml)及各聚合 POM 为准。

## 文档导航

- [分支与发布管理规范](docs/standards/git-workflow.md)
- [代码编写规范](docs/standards/coding-standard.md)
- [代码评审规范](docs/standards/code-review.md)
- [已整改功能回归检查](docs/standards/security-regression.md)
- [支付收单系统工程约束](docs/architecture/payment-engineering.md)
- [系统架构与服务边界](docs/architecture/system-architecture.md)
- [商户支付方式准入](docs/architecture/merchant-payment-capability-design.md)
- [支付链接设计](docs/architecture/payment-link-design.md)及[共享库构建与验收](docs/deployment/payment-link-rollout.md)
- [商户 OpenAPI 接入指南](docs/api/openapi/openapi-integration-guide.md)
- [OpenAPI 鉴权与加密流程](docs/api/openapi/openapi-security-flow.md)

## 工程结构

```text
component-library
├── component-core
├── component-nacos-encryption
├── component-excel
├── component-web
├── component-security
├── component-http
├── component-db
├── component-redis
├── component-mq
└── component-job

channel-library
├── payment-channel-api
├── payment-channel-core
├── payment-channel-mpgs
├── payment-channel-worldpay
├── payment-channel-scott-channel-a
├── payout-channel-api
├── payout-channel-core
└── payout-channel-scott-channel-a

finance-library
├── model-money
├── model-fee
├── model-reserve
├── model-settlement
├── core-fee
├── core-reserve
└── core-settlement

payment-library
├── payment-capability-library   # 商户支付方式治理与准入
└── payment-link-library         # 支付链接管理与查询

service-gateway
service-admin
service-merchant
service-checkout        # Hosted Checkout 收银台服务
service-openapi
service-payment
service-clearing
service-settlement
service-risk
service-data
service-payout
service-job
```

[`payment-library`](payment-library/pom.xml) 是 Maven 聚合父工程。两个子库各生成一个 JAR，由 Admin、Merchant 和 Payment 在进程内使用，无需单独启动。修改共享库后，从根工程构建三个服务并重新加载对应进程。具体步骤见[构建与升级](docs/deployment/payment-link-rollout.md#支付领域库构建与升级)。

## 技术基线

- Java：17
- Spring Boot：3.5.14
- Spring Cloud：2025.0.2
- Spring Cloud Alibaba：2025.0.0.0
- MySQL Connector/J：8.4.0（与 MySQL 8.4.x LTS 服务端版本对齐）
- Servlet / Validation：Jakarta EE 命名空间

说明：当前工程已升级到 JDK 17 兼容线，所有 Web、Validation、Nacos、Redis、RocketMQ、MyBatis-Plus、动态数据源、Fastjson2、Hutool、MapStruct 等依赖统一按 Spring Boot 3 / Spring Framework 6 生态版本管理。

## 环境与打包

根 `pom.xml` 统一维护 `dev`、`test`、`uat`、`prod` 四套 Maven profile。默认环境为 `dev`。

```bash
mvn -Pdev clean package
mvn -Ptest clean package
mvn -Puat clean package
mvn -Pprod clean package
```

打包时会通过资源过滤把 `@profiles.active@` 写入各服务的 `application.yml`：

```yaml
spring:
  profiles:
    active: @profiles.active@
```

各服务的环境配置文件保持一致：

```text
application.yml
application-dev.yml
application-test.yml
application-uat.yml
application-prod.yml
application-sample.yml
banner.txt
seata.conf
log-config/logback-spring.xml
```

Redis、RocketMQ、数据库、分表、Seata、XXL-JOB 等基础设施配置统一放到 Nacos Config，DataId 规范见 [Nacos 配置拆分规范](docs/deployment/nacos/README.md)。

## 测试入口

当前工程已预留单元测试入口：

```text
component-library/component-db/src/test/java/com/scott/payment/component/db/sharding/QuarterTableShardingAlgorithmTest.java
component-library/component-db/src/test/java/com/scott/payment/component/db/sharding/TransactionShardingDataSourceConfigurationTest.java
component-library/component-db/src/test/java/com/scott/payment/component/db/sharding/TransactionShardingRuleChecksumTest.java
service-openapi/src/test/java/com/scott/payment/openapi/OpenApiApplicationTests.java
```

执行测试：

```bash
mvn -Pdev test
```

## 开放 API 边界

商户侧收单、代付、查询、退款等开放接口统一进入 `service-openapi`：

```text
merchant/client -> service-gateway -> service-openapi -> service-payment/service-payout
```

`service-openapi` 负责 JWT 授权验签、报文解密、商户基础参数校验、产品权限校验、幂等、商户通知和渠道侧回调入口。

对外收单接口使用版本路径控制，例如 `POST /api/rest/payment/v1/authorization`；控制器通过 `@ApiVersion(apiVersion = 1)` 与 `{version}` 路径变量匹配。请求版本高于当前实现版本时，系统自动选择不超过请求版本的最高控制器版本。

系统级非法路径、未知 API、请求方法不支持和参数解析异常由 Web 组件统一拦截，并返回标准 JSON 错误结果。

渠道适配不作为独立微服务部署：

```text
service-payment -> payment-channel-api + payment-channel-core + selected payment Provider modules
service-payout  -> payout-channel-api + payout-channel-core + selected payout Provider modules
```

Payment 与 Payout 使用相互独立的 SPI、统一模型和 Registry。每个 Provider 独立 Maven Module，渠道侧回调统一进入 `service-openapi` 完成安全校验后，再分发到 `service-payment` 或 `service-payout` 做幂等和平台状态处理。

## 基本原则

1. 主干稳定，变更可追溯。
2. 代码遵循阿里巴巴 Java 开发手册风格，并结合支付系统的安全、幂等、审计和合规要求。
3. 所有业务变更必须经过 Pull Request、自动化检查和至少一名 Reviewer 审核。
4. 支付链路默认防重复、防篡改、防敏感信息泄露。
