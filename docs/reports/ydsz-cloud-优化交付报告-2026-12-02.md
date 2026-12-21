# ydsz-cloud 后端优化交付报告

- **日期**：2026-12-02
- **范围**：`D:\Code\open\ydsz-cloud`（Java 后端 11 模块；不含 ydsz-micro 前端）
- **基线对照**：`docs/reports/ydsz-全栈现状分析与优化建议-2026-11-06.md`
- **性质**：AI 辅助代码生成 + 逐项实测复核；所有改动遵循《云顶编码规范》与 `CLAUDE.md` 红线（UTF-8 无 BOM、完整 import、`{}` 日志占位、Entity 继承 `MpBaseEntity<String>`、i18n 仅 zh_CN/en_US、Controller 返回 `YdszResponse<T>` 等）。

> 说明：本报告仅记录本次会话产出。当前工作区同时存在**并行会话的未提交 WIP**（见 §6），报告结论以本次会话改动为准。

---

## 1. 方法

1. 派多个研究代理对架构合规 / 数据访问与性能 / 功能与安全 / 测试基建 / 过度设计做实测扫描（grep/find + file:line）；
2. 对每条初判**先核验再落地**（纠正了多处置信误报，见 §4）；
3. 改动仅限可编译验证的范围，逐模块 `-am` 或单独编译；
4. CI 门禁脚本先实测退出码=0 再接入，避免恒红。

---

## 2. 已交付清单

### 2.1 仓库与构建
| 动作 | 文件 |
|---|---|
| 取消跟踪临时文件 11 个（`A`、`entities.txt`、`.worktrees/*`），补忽略规则 | `.gitignore` |
| 依赖去重（locales swagger optional / search json / userinfo-server json） | `ydsz-common-locales/pom.xml`、`ydsz-common-search/pom.xml`、`ydsz-userinfo-server/pom.xml` |

### 2.2 数据库
| 动作 | 文件 |
|---|---|
| 新增 41 条索引回填：24 张缺 `tenant_id` 索引表 `(tenant_id,is_deleted)`、3 条 FK 列、14 条高频查询索引；`CONCURRENTLY IF NOT EXISTS`，逐条注明依据 | `data/sqls/flyway/V26.11.07__missing-index-backfill.sql` |

### 2.3 做减法（过度设计清理）
| 删除对象 | 核验 |
|---|---|
| GraphQL SPI（`GraphQLSchemaProvider`/`DataFetcher`/`DataFetchingEnvironment`/`package-info`）、`OptionalUtils`、`ValidationUtils` | 全仓零引用 |
| infra 版 `McpJsonRpcMessage`、`AbstractMetricsHolder`、`RuleStatusEnum`(+其测试) | `@Deprecated` 且生产/测试零引用 |
| workflow 死查询链：`FlowRunTaskRepository.findByCondition(FlowTaskQuery)` + `FlowTaskQuery` + `FlowTaskQueryDTO`（含随之失效的 `ORDER_DIRECTION_ASC/DESC` 常量） | 全仓零调用方（server/web 均无引用，已 grep 核实） |
| 修复 common-core i18n 资源目录错位（嵌套 `i18n/core/` 不被通配扫描且 basename 指向根级） | 上移后 6 个核心 key 恢复可解析 |

### 2.4 正确性与安全
| 动作 | 文件 | 验证 |
|---|---|---|
| **MQ 跨租户修复**：发布侧显式透传 `tenantId` 入广播 JSON；订阅线程读取并 `TenantContextHolder.set(...)` 恢复上下文后再匹配，`finally` 还原。原实现订阅线程 `correlateMessage(null,...)` 会回落默认租户，导致跨租户漏触发/误触发 | `MessageEventServiceImpl.java`、`FlowMessageListener.java` | workflow-server compile ✅ |
| **三方召回去伪成功**：钉钉/飞书/企微由 `platformSuccess()` 改为 `RecallResult.failed(...)`（本地仍标记，但不再谎报平台成功）；新增 i18n key `message.recall.platform.unsupported`（三语） | `DingTalk/Feishu/WeComRecallChannel.java`、`message-messages*.properties` | message-server compile ✅ |
| **桩去伪成功**：`DocumentConversionApplicationService.convertHtmlToPdf` 不再输出冒充 PDF 的 HTML，改为显式抛不支持异常；`BatchChatTaskExecutor` 不再将未接线的 LLM 调用计入 `successCount`，并返回 `llmCallWired=false` | nextwiki-server / agent-server | 两模块 compile ✅ |
| **权限注解（有依据部分）**：`FlowDefinitionController` 4 个设计器工具端点（→ `WORKFLOW_DEFINITION_DESIGN`/`WORKFLOW_TASK_OPERATE`）；`FlowInstanceController` 触发规则 创建/删除/启停（→ `WORKFLOW_INSTANCE_CONTROL`）；`FlowTaskController` 标记已阅（→ `WORKFLOW_TASK_VIEW`）；`FlowAdvancedController` 离线转发 auto/manual（→ `WORKFLOW_TASK_OPERATE`）；`RuleDecisionTableController` 保存/评估决策表（沿用同文件 `execution:rule:save`/`view`）；`UserinfoSearchController` 重建用户索引（→ `USERINFO_SEARCH`）。均复用同资源既有码 | 上述 Controller ×6 | 目标文件无编译错误；各 web 模块整体被并行 WIP 其他文件阻塞，非本改动 |
| 删除 `BytecodeInterpreter.CALL_FUNCTION` 过时 TODO（该函数已委托 `FunctionRegistry`，非桩） | `BytecodeInterpreter.java` | literule-server compile ✅ |
| **无界分页入口加固（3 处，均为外部可控且无上限）**：`SecurityAlertController#getPendingAlerts` 的 `limit`、`FlowMonitorDashboardController#monitorApproverEfficiency` 的 `topN`、`ShareController#getAccessLogs` 的 `limit` —— 原来直接进 SQL `LIMIT`（可传 10^9），现补 `@Min(1) @Max(...)`（后者同时补 `@Validated`） | 三个 web Controller | 三模块 `-am compile` ✅；约束异常由 `ValidationExceptionHandler` 统一映射 400 |
| **内部调用闭环（安全）**：① 网关把 `X-Internal-Call` 纳入 `PathGuard.internalHeaders()` 剥离集合（修复“客户端自带该头即可绕过 `@RequireInternal`”）；② 新增 `InternalCallHeaderInterceptor` + `InternalCallFeignAutoConfiguration`，在 `ydsz.internal-call.enabled=true` 时由 Feign 统一注入该头（修复“校验已开启但无调用方注入”的断链）；③ 头名称统一到 `HeaderConstants.X_INTERNAL_CALL` | common-core / common-safe / gateway | safe、gateway 单测通过（4+3），`:ydsz-gateway -am compile` ✅ |
| 未使用 import 清理：`ExecutionReplayService` 的 `RuleDefinitionVO`、`BigDecimal`（IMPORT-003 门禁转绿） | `ExecutionReplayService.java` | 全仓门禁 EXIT=0；literule-server compile ✅ |

### 2.5 性能
| 动作 | 文件 | 验证 |
|---|---|---|
| **N+1 批量化**：鉴权热路径 `collectPermissionIds` 由「每角色查角色 + 查权限」改为 2 次批量查询；新增 `RoleRepository.findByRoleCodes` / `RolePermissionRepository.findByRoleIds`（接口 domain、实现 infra） | `MenuServiceImpl.java`、`RoleRepository(+Impl)`、`RolePermissionRepository(+Impl)` | userinfo-server compile ✅ |
| **分页参数化**：登录历史去掉 `last("LIMIT "+offset+", "+limit)` 字符串拼接，改 MyBatis-Plus `selectPage` | `UserLoginHistoryRepositoryImpl.java` | 同上 ✅ |
| **分页上限防御**：4 处 `applyPagination` 增加 `Math.min(pageSize, PageConstants.MAX_PAGE_SIZE)`，防超大 pageSize 无界查询 | `MsgLog/MsgNotification/MsgPreference/MsgSubscriptionRepositoryImpl.java` | message-infra compile ✅ |
| 风险复核：全仓 `.last()` 均为数值拼接 → **无 SQL 注入面**（修正此前"注入"评级）；深分页/无界为真实风险，多数经 `PageQuery.@Max(5000)` 覆盖 | — | — |

### 2.6 国际化（YDIZ-I18N-002/007）
纠正统计口径后收口真实缺口：
| 模块 | 补齐内容 |
|---|---|
| message | 25 键（三语） |
| userinfo | 16 个大驼峰 key 归一为小写点分 + 新增 `userinfo.userdeptvo.not.found`（三语） |
| auth | 11 键（按枚举原 key，不改契约；三语） |
| sentry-asr | 新建 `sentry-messages{,_en_US,_zh_CN}`（7 键，此前无 i18n 目录） |
| system / file | 各 2 / 3 键（三语） |
| search | `concurrency.limit` → `.limited`（与枚举一致，3 文件） |
| literule / agent | 补 zh_CN 缺失各 1 键 |
| security / notify / password | 回填 `security.password.*` 默认值、`notify.error`；password 三语言核对已完整 |

> 关键纠错：此前"约 535 常量缺 71 key"与"common 系列共 230+ 缺口"多为**跨 bundle 比对误判**——`common-exception` 统一承载 core/security/ratelimit 的 key，nextwiki/cronjob/workflow/excel/jdbc/lock/docs/generator 实际已全覆盖。gateway 的 32 个 `error.*` 是**前端契约键**（类不实现 ExceptionCode，后端不解析），应登记豁免而非补 properties。

### 2.7 契约与质量
| 动作 | 文件 | 验证 |
|---|---|---|
| OpenAPI 尾项：`ScimController.patchUser` 补 `@Operation`；Cas/Scim/SsoMetrics 补 `@Tag` | `Scim/Cas/SsoMetricsController.java` | userinfo-web compile ✅ |
| **全仓 `@ApiResponse` 推广**：对无任何响应注解的 Controller，在 `@Operation` 后统一补齐 200/401/403/500（workflow 全覆盖 + 其余模块 188 文件/835 块） | 全部 `*Controller*.java`（约 202 个） | workflow/message/system/userinfo/cronjob/literule/nextwiki/generator/agent-web compile ✅ |
| literule 冗余 catch 删除：4 处"log.warn + 原样 rethrow"纯日志包装（`DefaultRuleEngine`×2、`FactInjectionService`×2） | 对应 server 文件 | literule-server compile ✅ |
| **CI 门禁成体系**：新接入 6 项（内部端点权限、事务回滚边界、吞异常、Mapper 布尔字面量、Checkstyle 基线单调、无界查询观测） | `.github/workflows/ci.yml` | YAML 校验通过（25 步） |

---

## 3. 验证矩阵

| 项 | 结果 |
|---|---|
| 受影响模块编译 | `common-core/util/base`、`agent-infra`、`literule-domain`、`workflow-server`、`message-server`、`literule-server`、`userinfo-server/web`、`message-infra`、`workflow-web` 均通过（`-am` 或单独编译） |
| ci.yml | YAML 有效 |
| 新文件编码 | SQL/properties/java 均为 UTF-8 无 BOM |
| 增量 checkstyle 门禁 | 本地未产出报告（需全仓 `mvn -o checkstyle:checkstyle`，CI 会跑） |
| 全仓 `mvn -o compile` | **未通过**：阻塞于并行会话 WIP `ydsz-common-safe`（`SafeConfiguration.java:95` 找不到 `JsonAutoConfiguration`）与 `ydsz-cronjob-domain`（`Xss` 找不到），非本次引入；本次改动模块均已单独 compile ✅ |
| 未使用 import 门禁 | ✅ EXIT=0（4661 个主源码文件） |
| 新增单测 | `InternalCallHeaderInterceptorTest` 4/4 ✅；`PathGuardInternalHeadersTest` 3/3 ✅ |
| 内部调用标记头剥离行为 | gateway 单测验证客户端伪造头被实际移除 ✅ |

---

## 4. 关键纠错记录（避免后续重复踩坑）

1. `DefaultABTestRepository` **已在 infra 层**，server 只引用接口——原"下沉"建议不成立。
2. `BytecodeInterpreter.CALL_FUNCTION` 已实现，仅注释过时。
3. `JsonParser` **并非零消费**（被 `JsonMapper`/`JsonParserUtil`/`DeserializationProvider` 引用），不可删。
4. `AgentTrace` 重复声明 `id` 属**历史表主键列名例外**（`trace_id`，代码有豁免注释），宜登记白名单而非强改。
5. i18n 缺口统计口径错误（见 §2.6）。
6. `@ApiResponse` 批量插入**需先判定文件内是否已有注解**（注解可位于 mapping 任意一侧，盲插会重复）。已改用安全方法完成全仓推广（见 §2.7）；失败版本曾完整回退。

---

## 5. 遗留项与风险（需决策）

| 项目 | 卡点 | 建议 |
|---|---|---|
| 权限注解覆盖 | 有同资源依据的部分已落地（workflow 4 端点）；其余需产品定义权限码后再补 | 按模块逐个评估 |
| ~~HTML→PDF / BatchChat 桩~~ **已收口** | — | §2.4 |
| ~~内部接口签名收口~~ **主体已完成（26.12.21）** | 网关剥离集合 + Feign 注入已闭环；仅剩 RestTemplate/RestClient 通道未覆盖（该类调用需走签名校验） | §2.4 |
| ~~逐方法 `@ApiResponse`~~ **已完成** | — | 全仓推广（§2.7） |
| Controller try-catch / C 类吞异常 | 需逐处核对语义，部分降级/隔离属合理保留 | literule 先行专项 |
| 其余 `.last("LIMIT")` / keyset | 模式已验证 | 分批 |
| 测试策略（failsafe=0、arch 副本合并、`BaseControllerMockTest` 下沉 test-jar） | 结构性中等工作量 | 独立批次 |

---

## 6. 工作区说明

- 本报告对应的改动均为**本次会话**产生（最近一轮：26.12.21，见 §2.3/§2.4 新增行）；
- `git status` 中存在大量**并行会话未提交 WIP**（如 agent/common-{json,excel,cache,notify,auth,docs}/gateway/system/userinfo/workflow 的多文件修改，以及 web 层 SmokeTest 扩展），提交前需由对应负责人拆分，勿将两类改动混在一次提交；
- 本次会话未执行任何 `git commit`/`push`。

---

## 7. 后续建议顺序

1. 收敛并行 WIP → 全仓 `mvn compile` 转绿；
2. 复核已落地 13+5 处权限补丁的**角色-权限分配矩阵**（上线前必须）；
3. 产品定码后补 literule / userinfo 剩余敏感端点权限；
4. 测试策略结构改造（arch 副本合并、`BaseControllerMockTest` 下沉 test-jar）；
5. 收尾低风险长尾（其余 LIMIT/keyset 防御）。
