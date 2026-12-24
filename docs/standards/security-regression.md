# 已整改功能回归检查

## 运行

在仓库根目录使用 JDK 17、Maven 和 Python 3.9 或以上版本。先确认 `mvn -version` 使用 JDK 17。日常检查和包含隔离数据库的完整检查任选其一，后者包含前者。

```bash
python3 -B scripts/verify-security-regression.py
python3 -B scripts/verify-security-regression.py --with-docker
```

完整检查要求 Docker 引擎正常运行，并可取得 Testcontainers 所需镜像。U03、U46 使用独立 MySQL、Redis 和合成数据，不能指向业务库。容器不可用、测试跳过或缺少报告都会使完整检查失败。依赖已缓存时可加 `--offline` 限制 Maven 联网，此参数不控制镜像拉取。

[登记表](../../scripts/security-regression.tsv)保存问题编号、执行环境、测试类全名和必跑方法。同名类按包名区分。脚本执行登记类中的所有测试，再核对本轮生成或更新的 Surefire XML。已有旧报告、缺少类或方法、失败、错误和跳过均不能作为通过证据。新增或重命名时一并维护相应条目。新增编号还要更新[检查脚本](../../scripts/verify-security-regression.py)要求的编号集合。

## 复核范围

| 登记项 | 必查行为 |
|---|---|
| U38 | 任务编辑保留当前状态，处理过期版本、冲突状态及停用后的触发时间。 |
| U43、U33 | 角色授权、人员分配和保留权限边界，商户同一会话撤空和恢复。历史授权迁移另行验收。 |
| U44、U20、U32 | 订单、操作、商户通知、渠道回调和分析按账号商户范围查询。留空沿用当前范围，指定商户与其取交集，空范围不能扩大。 |
| U45、U09 | 交易资金动作与商户范围、退款额度策略、资金账户读写及审批权限。 |
| U52 | 重发目标授权、重试任务标识及消费端校验。前端连点和重试由商户通知页面用例验证。 |
| U12、BK-01、U36 | 商户资料与白名单权限、异步导出及历史文件下载范围。 |
| U46 | 白名单变更与缓存失效。容器检查补充 OpenAPI 在白名单变化后的实际查询。 |
| U15、U16、BK-03、FE-02、LOGIN-MFA | 错误次数与锁定、并发验证、绑定请求、强制 MFA 和改密后的凭据撤销。 |
| OP-MFA、U01、U02、BK-02 | 操作与会话绑定、一次消费、两端接入材料权限、完整包内容及密钥变更。FE-04 的交互和材料说明由前端检查。 |
| U03、U13 | 密钥存储与迁移、审计元数据和敏感信息遮蔽。容器检查补充存量迁移和加密读写。 |

本检查关注已登记的整改行为。迁移工具的生产执行、真实回调投递、业务账号联调、整仓测试及代码规范检查各自保留独立验收记录。

## 提交前和持续集成

[提交前脚本](../../.githooks/pre-commit)先检查暂存差异格式。服务、共享库、SQL、构建或检查脚本变化时，在临时目录导出 Git 暂存区，运行常规测试后清理。只含普通文档的提交仅执行格式检查。临时运行下列命令不会创建提交。

```bash
git -c core.hooksPath=.githooks hook run pre-commit
python3 -B scripts/verify-security-regression.py --staged --with-docker
```

自动启用前检查 `git config --show-origin --get core.hooksPath` 和 `.git/hooks` 中的自定义钩子。原来没有设置和自定义钩子时可用 `git config --local core.hooksPath .githooks`，撤销本次新增设置用 `git config --local --unset core.hooksPath`。已有钩子应合并调用，避免覆盖。

推送、PR 和手动触发由 [Backend Quality](../../.github/workflows/quality.yml) 的 `security-regression` 独立执行检查脚本自测及完整容器回归。可单独验证检查脚本。

```bash
python3 -B -m unittest discover -s scripts/tests -p test_security_regression.py -v
```
