# Controller 内 try-catch 豁免清单

> 依据：《云顶编码规范》「Controller 不写错误处理，异常统一交全局 advice」。
> 本清单登记**经评审确认必须保留**的少数 catch 站点及理由；未登记站点一律不得出现 try-catch。
> 复核方式：`grep -rn "catch (" --include=*Controller.java ydsz-*/*/src/main/java` 结果应仅含本清单条目。

## 一、登记豁免

| 文件 | 行号 | 场景 | 保留理由 |
|---|---|---|---|
| `ydsz-common/ydsz-common-socket/src/main/java/com/njydsz/common/socket/admin/WebSocketAdminController.java` | 153、191 | 管理端强制断开/推送，失败时在响应 Map 中回填 `success=false` 与本地化错误码 | 属「降级返回部分结果」语义，且 `common-socket`（L4）不应反向依赖 `common-web`（L5）以复用 `ControllerFallbackSupport`；如需消除，应把降级支持下沉到更底层模块后再评估 |

> 原登记项 `LdapSyncController#triggerSync` 已于 2026-12-21 完成改造：状态机与审计下沉到 server 层 `LdapSyncCoordinator`，Controller 不再出现 try-catch。

## 二、性质说明（非豁免，属误报澄清）

- `ydsz-cronjob/ydsz-cronjob-server/src/main/java/com/njydsz/cronjob/server/core/executor/GlobalConcurrencyController.java`
  该类位于 **server 模块**（领域/应用服务），并非 web 层 Controller，不适用「Controller 禁 try-catch」条款。
- `ydsz-userinfo/ydsz-userinfo-web/src/main/java/com/njydsz/userinfo/web/controller/LdapSyncController.java`
  原 catch 用于在重抛前记录同步状态与历史（审计副作用）；已于 2026-12-21 将审计逻辑上移
  server 层 `LdapSyncCoordinator`（含状态机 + 历史），Controller 仅委托，异常交全局 advice。

## 三、已完成改造的范围（不再出现 try-catch）

以下模块的 web Controller 已全部清零：
`workflow`、`literule`、`userinfo`（除上述 LDAP）、`system`、`cronjob`、`agent`、`message`、`nextwiki`、`generator`。

替代手段（统一组件）：
- `com.njydsz.common.web.support.ControllerFallbackSupport`：`orDefault` / `orNull` / `runQuietly` / `parseLong` / `parseInt`
- `com.njydsz.common.web.support.ExportResponseSupport`：二进制导出流式写入容错
