# Design: 业务申请提交模块

## Context

见 proposal.md - Why：仓库当前只有 OpenSpec 脚手架（无业务代码），需从零规划业务申请提交模块。约束：

- Java 21、Spring Boot、MySQL、Redis、JUnit 5
- 主 `openspec/specs/` 为空，本变更是全新增量
- 行为契约见 `specs/business-application-submission/spec.md`
- 幂等判定依据 `(user_id, idempotency_key)`：spec 已确定按用户隔离；键只从 `Idempotency-Key` 请求头读取（D1），TTL 与保留策略见 D8

## Goals / Non-Goals

**Goals:**

- 定义 `POST /api/v1/business-applications` 的 API 契约与错误响应形态
- 定义 `business_application` 表结构与约束（DDL 级别）
- 定义申请编号生成策略、幂等实现、事务边界、访问控制方案
- 定义测试验收标准与 spec 场景的映射

**Non-Goals:**

- 申请状态流转（`PENDING` 之后的审批/取消等）——只定义初始状态
- 申请查询/列表/详情 API（本次只写不读）
- 幂等键的服务端下发接口（键由客户端生成，经 `Idempotency-Key` 请求头传入，见 D1）
- 消息队列、异步处理、多币种等扩展

## Decisions

### D1: API 设计

- 端点：`POST /api/v1/business-applications`
- 请求体（只承载业务字段）：

```json
{ "amount": 1000.00 }
```

- 请求头（幂等键唯一来源，D1 决策）：`Idempotency-Key`
  - **校验规则**：长度 1–64 字符；字符集 `[A-Za-z0-9._:-]`；**大小写敏感**、原样存储（不做 trim 后的小写化——`ABC` 与 `abc` 是两个不同的键，符合幂等键"客户端自定语义"惯例）
  - **缺失 / 空白** → 400 `{ "code": "IDEMPOTENCY_KEY_REQUIRED" }`
  - **非法（超长或含非法字符）** → 400 `{ "code": "IDEMPOTENCY_KEY_INVALID" }`
  - 请求体中若出现 `idempotencyKey` 字段则**忽略不映射**（不报错，避免与 DTO 演进冲突）
- 响应：`201 Created`（首次提交与幂等重放同码，见 D6）

```json
{ "applicationNo": "BA-20261225-a1b2c3d4e5f6", "status": "PENDING", "amount": 1000.00 }
```

**备选方案**：请求体携带键（被否——头字段更符合幂等惯例、不易被序列化遗漏，且请求体扩展字段时键通道不受影响）；键做 trim/小写归一（被否——归一规则需跨客户端对齐，原样存储 + 大小写敏感更简单）；长度上限 64（与 DDL `VARCHAR(64)` 对齐，超过即 400 而非截断）。

> **同步标记**：spec.md（键来源与 400 场景）、tasks.md 6.1/6.2/6.3 —— 已同步。

### D2: 数据库表设计

```sql
CREATE TABLE business_application (
  id                   BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  application_no       VARCHAR(24)     NOT NULL COMMENT 'BA-<yyyyMMdd>-<12位hex>',
  user_id              BIGINT UNSIGNED NOT NULL,
  amount               DECIMAL(18,2)   NOT NULL,
  status               VARCHAR(16)     NOT NULL DEFAULT 'PENDING',
  idempotency_key      VARCHAR(64)     NOT NULL,
  request_fingerprint  CHAR(64)        NOT NULL COMMENT '请求体 SHA-256 hex，规范化后计算',
  created_at           DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at           DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_application_no (application_no),
  UNIQUE KEY uk_user_idem (user_id, idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- `uk_application_no`：申请编号全局唯一，编号冲突重试的最终裁判
- `uk_user_idem`：幂等兜底，**DB 是幂等正确性的唯一真相源**（Redis 只是加速层，见 D4）
- `request_fingerprint`（D2 决策）：`SHA-256` over 规范化请求体，hex 64 位
  - 规范化规则（`v1:` 版本前缀防算法漂移）：`"v1:" + amount`，amount 以 DECIMAL scale-2 字符串表示（如 `"1000.00"`）→ UTF-8 → SHA-256；字段按固定顺序拼接，未来新增字段时按定义顺序追加
  - 等价性（OQ1 定论）：`100`、`100.0`、`100.00` 规范化后均为 `"100.00"` → 相同指纹；超过两位小数的金额**不在规范化层舍入**，而在校验层直接拒绝（`AMOUNT_INVALID`，见 D6）
  - 同键 + 同指纹 → 幂等重放（返回原申请）；同键 + **不同**指纹 → 409 `{ "code": "IDEMPOTENCY_PAYLOAD_MISMATCH" }`（客户端复用键却改了金额，静默返回原结果会让新金额凭空消失）
  - 指纹同时写入 Redis 占位符（见 D4），Redis 路径与 DB 路径判定一致
  - 只覆盖业务字段（`amount` 及未来扩展）；`userId`/`idempotencyKey` 是作用域键，不进指纹
- `DECIMAL(18,2)`：银行金额惯例，避免浮点误差；**技术上限 9999999999999999.99**（OQ1 定论：第一版采用技术上限，不另设未经业务确认的金额上限）——超两位小数或超上限的金额在校验层统一 400 `AMOUNT_INVALID` 拒绝，不静默舍入（D6）
- 迁移用 Flyway（`V1__create_business_application.sql`）

**备选方案**：幂等记录独立成表 `idempotency_record`（被否——当前只有一种写操作，`uk_user_idem` + `request_fingerprint` 足够；出现第二种幂等写操作时再抽表）；`status` 用枚举/TINYINT（被否——VARCHAR 便于后续扩展状态且不涉及跨系统对齐）；同键不同 payload 静默返回原结果（被否——新金额被静默丢弃，客户端无从察觉；409 显式报错成本更低）。

> **同步标记**：spec.md（同键不同 payload → 409 场景 + 金额 scale/上限需求段与「金额超两位小数被拒绝」新场景 + 指纹等价断言）、tasks.md 2.1/3.1/3.2/4.1/6.1/6.3 —— 已同步。

### D3: 申请编号生成策略

- 格式：`BA-<yyyyMMdd>-<12位小写hex>`，如 `BA-20261225-a1b2c3d4e5f6`
- 随机段：`SecureRandom` 生成 6 字节 → hex 编码（48 位随机）
- 生成流程：生成编号 → 随申请记录在同一事务内 INSERT → 捕获 `DuplicateKeyException`（键名判别见 D5）→ 重新生成编号重试，**至多尝试 3 次（含首次，不是重试 3 次后再第 4 次）**（OQ5 定论）；3 次均碰撞 `uk_application_no` → 500 `INTERNAL_ERROR`；若违反的是 `uk_user_idem` 则走幂等收敛分支（D4/D6），不占用编号重试
- 冲突概率（D3 决策：8 位 → 12 位）：
  - 8 位 hex（32 位空间）：单日 10 万单量级下生日碰撞概率 ≈ 68%，靠 3 次重试兜底几乎必失败——**否掉**
  - 12 位 hex（48 位空间 ≈ 2.8e14）：单日 10 万单碰撞期望 ≈ 0.018 次/日，重试仅作安全网——**采纳**
  - 长度核算：`3 + 8 + 1 + 12 = 24`，恰好占满 `VARCHAR(24)`，DDL 仅改注释不改列宽
- 16 位 hex 不再加长：需扩列到 VARCHAR(28)，12 位下碰撞已可忽略，收益边际

**备选方案**：数据库自增序列 / 号段模式（被否——需要额外表或锁，且编号可读性差）；雪花 ID（被否——引入机器位与时钟回拨问题，超出需求）；UUID 直接做编号（被否——无日期可读段、更长）。

> **同步标记**：spec.md 编号需求段（12 位 hex 格式断言 + 至多 3 次尝试/耗尽 500/`uk_user_idem` 不占重试）与「并发冲突时重试」场景补充断言、tasks.md 3.3/5.2 —— 已同步。

### D4: 幂等设计（Redis 第一道 + DB 兜底）

流程（提交申请）：

1. **Redis SETNX 占位**：`SET idem:{userId}:{idempotencyKey} <placeholder> NX EX <ttl>`
   - 占位值为 JSON：`{"status":"IN_PROGRESS","ownerToken":"<128-bit hex>","fingerprint":"<v1 摘要>","createdAt":"<ISO-8601>"}`；`ownerToken` 由 `SecureRandom` 生成 16 字节 hex，用于后续回填/释放的所有权判别；`createdAt` 为占位写入时间，供对账判龄（OQ3，见下）
   - 设置成功 → 首次提交，继续创建
   - 设置失败（键已存在）→ 经 **Lua `read.lua`** 原子读取值：
     - `status=DONE` → 比对指纹：一致 → 按原 `applicationNo` 返回原申请结果（replay）；不一致 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`（D2）
     - `status=IN_PROGRESS` → 并发重复提交：等待有界（~3s，退避 50/100/200ms + jitter）轮询 DB 查原记录；查到 → 返回原结果；查不到 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`（D6）
2. 生成编号、组装记录、**在事务内 INSERT**（`uk_user_idem` 为正确性最终裁决，见下）
3. 事务提交成功 → **事务后**经 **Lua `backfill.lua`**（校验 ownerToken 匹配才写入）：`SET idem:{userId}:{key} {"status":"DONE","applicationNo":"...","fingerprint":"...","createdAt":"..."} EX <ttl>`
4. 事务回滚/失败 → 经 **Lua `release.lua`**（同样校验 ownerToken）：`DEL idem:{userId}:{key}`，允许同键重试

- Lua 脚本要点：`read.lua` = 单键 GET（防读-判竞态）；`backfill.lua`/`release.lua` = `GET → 比对 ownerToken → SET/DEL` 原子化，避免"回填/释放了别人刚占的位"。**DONE 态无 ownerToken**（步骤 3 回填的 JSON 只含 applicationNo/fingerprint/createdAt）：`backfill.lua`/`release.lua` 比对时现值为 DONE 态 → 直接跳过、不 SET/DEL——已回填的 DONE 结果不受任何迟到的 release 影响（保护"提交成功 → backfill"之间的提交尾巴）。用 `DefaultRedisScript` 预加载（EVALSHA 缓存），NOSCRIPT 时 Spring Data Redis 自动回退 EVAL 并重新加载
- **正确性分层**：DB `uk_user_idem` + 记录本身是唯一真相（source of truth）；Redis 只是加速层。任何 Redis 异常路径的兜底：
  - 键存在（走 Redis 分支）但 DB 查无原记录且无 IN_PROGRESS 持有者 → 按占位失效处理，惰性修复（release 后走创建路径）
  - Redis 网络超时/宕机 → 该请求降级为 DB-only 路径（SETNX 视为失败前先试一次快速探活；仍异常则直连 DB，靠 `uk_user_idem` 拦截重复，正确性不降级）
  - **严格模式开关**：`idem.redis.strict=true` 时，Redis 不可达直接 503 `IDEMPOTENCY_STORE_UNAVAILABLE`（D6/Risks 权衡项，默认 false 即降级模式）
- **回填失败的补偿（OQ2 定论：进程内有界重试）**：backfill 异常（键被逐出、Redis 抖动）→ 记 WARN 日志 + 投递**进程内有界重试**（次数上限可配置 `idem.backfill.retry-limit`，短退避后重试；达上限再记 WARN 后放弃，不无限循环）。定位：**仅优化 Redis 命中率、非正确性路径**——DB 才是真相源，重试丢失后的重复请求由 DB 兜底拦截；内存态**进程重启可丢失**（可接受）。第一版不引入 Outbox/MQ。不影响本次响应（仍返回 201，申请已落库）；TTL 过期后的重复请求走 DB 分支查原记录返回，正确性不受影响
- **对账（reconciliation，OQ3 定论）**：低频定时任务，以占位 JSON 中的 `createdAt` 判龄，**超龄阈值可配置**（`idem.reconcile.older-than`，默认 60s，且须 ≥ 2× TxService 事务超时 30s，见 D5 不变式——启动断言）。处理规则——超龄且 **DB 无记录** 才动手：`IN_PROGRESS` → 按 ownerToken 释放；DB 有记录但 Redis 缺失（TTL 过期/被逐出）→ **惰性重建 `DONE` 占位**。**释放的 DB 复查时机**：不在任务开始时一次性查完，而是**紧邻 Lua `release.lua` 执行前**对每个候选键重查 `(userId, key)`——把"扫描→DEL"的窗口从任务级压缩到毫秒级；即便复查仍漏（持有者恰在复查后、释放前提交），误释放也**非正确性事故**——持有者提交成功后，后续同键重复请求由 `uk_user_idem` 收敛回原记录（见 Risks）。不清理：未超龄的活跃请求、已存在的 `DONE` 结果、他人重新取得的占位（ownerToken 判别）。对账窗口 ≥ 2× TTL（48h）

**备选方案**：仅 DB 唯一约束（被否——重复请求要打到 DB 才能拦截，且无法回填原结果需二次查询）；仅 Redis（被否——键过期/逐出后重复请求会创建第二条）；纯 SETNX 无 Lua（被否——回填/释放无法判别所有权，会误删他人占位）。

> **同步标记**：tasks.md 4.1（占位 `createdAt`）/4.4（进程内有界重试）/4.5（对账判龄）重写；spec.md 503 `IDEMPOTENCY_STORE_UNAVAILABLE` 场景 + 「DB-only 并发冲突收敛到原结果」新场景（OQ4）—— 已同步。

### D5: 事务边界（外层协调者 + 内层事务服务）

- **两个 bean，避免自调用失效**：
  - `ApplicationSubmitService`（协调者，**无** `@Transactional`）：Redis 占位 → 调用内层事务服务（编号重试 + `DuplicateKeyException` 判别）→ 事务提交后回填/释放
  - `ApplicationSubmitTxService`（内层 bean，`@Transactional(propagation = REQUIRES_NEW, timeout = 30)`）：单轮 编号生成 + INSERT，异常原样抛出。`timeout = 30`（秒）注解硬编码、不入配置——Spring 将其下推为**语句级协作超时**（Hibernate 按剩余时间设 `setQueryTimeout`，驱动 `KILL QUERY` 取消在途语句），**不是 DB 侧事务终止**：语句间隙与提交尾巴不受约束，属尽力而为的上界而非数学保证。**不变式**：`idem.reconcile.older-than`（60s）≥ 2× 该值——对账判龄给事务超时留 2× 余量（结构性/统计性保证，非数学证明），启动断言（tasks 4.3）
- 协调者**跨 bean 注入**内层服务（不能 self-inject/this 调用——`REQUIRES_NEW` 挂在内层方法的代理上，自调用绕过代理则挂起不生效）
- 编号重试循环在协调者：**先做异常族路由**——INSERT 路径上"胜者可能仍在途"的异常共四族：`DuplicateKeyException`（1062）、`CannotAcquireLockException`（1205/3572）、`DeadlockLoserDataAccessException`（1213）、`QueryTimeoutException`（1317，TxService 语句超时先到）。并发方撞胜者未提交的重复键时，唯一性检查的 S 锁等待可能让其表现为后三族而非立即 1062（最坏阻塞 ≈ 自身 timeout 30s 先到；`innodb_lock_wait_timeout` 50s 只是内核兜底）——四族统一进下列判别；四族之外的 `DataAccessException`（如非唯一约束的 `DataIntegrityViolationException`）仍走全局兜底 500
- 键名判别（解析异常 message / `SQLState` + constraint name；后三族通常无键名，以重查结果为准）：
  - 违反 `uk_application_no` → 重新生成编号，重试下一轮（每轮独立新事务；**至多尝试 3 次含首次，OQ5/D3**——3 次均冲突 → 500 `INTERNAL_ERROR`）
  - 违反 `uk_user_idem`（或后三族）→ 幂等分支，**DB-only 收敛规则（OQ4 定论）**：冲突后**重查** `(userId, key)` 原记录——重查须在 **TxService 事务外** 且**走主库**（事务内重查受快照隔离限制看不到对方刚提交的行；只读副本复制延迟同样看不到）——① 查到且 fingerprint 相同 → 返回原申请（replay，201 同体）；② 查到但 fingerprint 不同 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`；③ 重查暂查不到（并发事务尚未提交、隔离可见性窗口）→ **有界等待**（每 50ms 重查，上限可配置 `idem.db-only.wait-limit`，默认 10 次 ≈ 500ms）；等待超时仍无记录 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`（客户端持同键重试即收敛：胜者已提交 → replay；胜者已死 → 新一轮尝试）。**不得落 500 兜底**——异常族路由 + 三分支共同穷尽该键位全部合法终态（对应 spec 场景「DB-only 并发冲突收敛到原结果」）。注意：`uk_user_idem` 冲突**不进入编号重试**，走本收敛分支而非上面的编号循环
- 边界顺序：`SETNX 占位 → TxService(编号+INSERT，含重试循环) → backfill.lua / release.lua`
- 回填严格在事务提交**之后**（`TransactionSynchronizationManager` afterCommit 或协调者在 TxService 返回后执行——选后者，更显式）
- 不引入分布式事务：Redis 与 DB 通过"先占位、后回填、失败释放"达成最终一致，最坏情况是 DB 兜底多拦一次

> **同步标记**：tasks.md 5.1–5.4 重写（双 bean 结构 + 键名判别）；`uk_user_idem` 收敛规则按 OQ4 定稿（重查→指纹比对→有界等待→409+`Retry-After`，不落 500）、`uk_application_no` 重试次数按 OQ5 定稿（至多 3 次含首次，耗尽 500）；spec.md「DB-only 并发冲突收敛到原结果」新场景（OQ4）+ 编号冲突场景补充断言（OQ5）—— 已同步。

### D6: 错误处理（契约表 + 并发等待）

| 场景 | HTTP | code | 备注 |
|---|---|---|---|
| 未认证 | 401 | — | 认证过滤器统一处理 |
| `Idempotency-Key` 缺失/空白 | 400 | `IDEMPOTENCY_KEY_REQUIRED` | D1 |
| `Idempotency-Key` 格式非法 | 400 | `IDEMPOTENCY_KEY_INVALID` | D1：1–64 字符、`[A-Za-z0-9._:-]` |
| `amount` null / ≤ 0 / 超两位小数（OQ1，不舍入） | 400 | `AMOUNT_INVALID` | Bean Validation + 自定义空值检查；上限为 DECIMAL(18,2) 技术上限 9999999999999999.99，不设未经业务确认的限制 |
| 同键不同指纹 | 409 | `IDEMPOTENCY_PAYLOAD_MISMATCH` | D2 |
| 同键同指纹，原记录仍在处理中（Redis 占位命中） | 409 | `IDEMPOTENCY_IN_PROGRESS` | 附 `Retry-After: 1` 头 |
| 同键同指纹，DB-only 有界等待超时（OQ4） | 409 | `IDEMPOTENCY_IN_PROGRESS` | 附 `Retry-After: 1` 头；D5 收敛分支③ |
| 同键同指纹，原记录已提交 | 201 | — | 同体返回原申请（客户端无需分支） |
| Redis 不可达且 strict 模式 | 503 | `IDEMPOTENCY_STORE_UNAVAILABLE` | D4 权衡项 |
| 编号重试耗尽（3 次均 `uk_application_no` 冲突，OQ5）/ 其他未预期异常（含四族收敛分支之外的 `DataAccessException`，如非唯一约束的 `DataIntegrityViolationException`） | 500 | `INTERNAL_ERROR` | 不暴露堆栈；D5 异常族路由 |

- 全局 `@RestControllerAdvice`：Bean Validation → 400、`IdempotencyKeyRequiredException`/`IdempotencyKeyInvalidException`/`AmountInvalidException` → 400、`IdempotencyPayloadMismatchException`/`IdempotencyInProgressException` → 409、`IdempotencyStoreUnavailableException` → 503、兜底 `Exception` → 500
- 幂等分支的 `DuplicateKeyException` 在协调者内捕获（键名判别，D5），不进全局处理器
- **并发等待策略（Redis 占位 `IN_PROGRESS` 路径）**：读到 `IN_PROGRESS` 后，请求方有界等待 ~3s（退避 50/100/200ms + jitter）轮询 DB；原记录提交后返回 201 同体；超时仍无 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`，客户端持同键重试即可收敛到 replay。**DB-only `uk_user_idem` 冲突路径**的等待则更短（D5/OQ4：每 50ms、默认 10 次 ≈ 500ms）——两条路径独立配置，勿混淆

> **同步标记**：spec.md 409 `IDEMPOTENCY_IN_PROGRESS` 场景（并 503）+「金额超两位小数被拒绝」「DB-only 并发冲突收敛到原结果」新场景追加；tasks.md 6.3/6.4；D6 金额行按 OQ1、500 行按 OQ5、DB-only 409 行按 OQ4 更新 —— 已同步。

### D7: 访问控制与 userId 可信来源

- Spring Security 过滤器链：未认证 → 401（`POST /api/v1/business-applications` 为 `authenticated()`）
- **userId 只从 SecurityContext principal 取**：Controller 将 `userId` 作为显式方法参数传给 Service（Service 不直接依赖 `SecurityContextHolder`——便于单测、且杜绝请求体字段混入）；请求体若含 `userId` 字段则忽略/不映射
- 指纹排除 `userId` 与 `idempotencyKey` 本身（D2）：只覆盖业务字段，同用户换键提交相同金额不受指纹干扰
- 幂等键命名空间含 `userId`：`idem:{userId}:{key}`，天然实现按用户隔离
- **日志脱敏**：结构化日志中 `userId` 保留前 4 位 + `***`，`idempotencyKey` 保留前 8 位 + `***`（截断哈希或掩码），避免 PII/凭据类字段全量落盘

> **同步标记**：tasks.md 6.1（Controller 显式传参）/ 7.1–7.2（脱敏）；spec.md 无新行为 —— 已同步。

### D8: 保留期、TTL 与清理策略

- **Redis TTL**：占位与 DONE 结果均 `EX <ttl>`，默认 ~24h，可配置（`idem.redis.ttl`）。TTL 只影响性能层命中率，**正确性永不依赖 TTL**——TTL 过期后重复请求由 DB `uk_user_idem` 分支兜底查原记录返回（D4）
- **DB 保留期**：申请记录按业务保留策略保留（不随 Redis TTL 清理）；`uk_user_idem` 索引长期存在，replay 查询始终可用
- **清理与键复用**：若未来引入 DB 归档/清理（超出本 change），归档窗口内被清掉的 `(userId, key)` 再次出现时视为**新申请**（DB 无冲突记录）——需在保留策略文档中显式声明该语义，避免客户端误以为永久幂等
- **对账窗口**：对账任务回看窗口 ≥ 2× TTL（48h），覆盖"TTL 过期 + 客户端延迟重试"的最大竞态带

> **同步标记**：tasks.md 新增配置项与对账任务 —— 已同步。

## Risks / Trade-offs

- **Redis 与 DB 幂等状态不一致**（回填失败、TTL 过期后重复提交）→ DB `uk_user_idem` 兜底；TTL 过期后重复请求走 DB 分支查原记录返回（查询按 `uk_user_idem` 命中，正确性不受影响）
- **Redis 单点**：宕机时幂等拦截退化为 DB 兜底，正确性不变 → 接受该权衡（生产可换 Redis Sentinel/Cluster）；strict 模式开关留待运维要求时启用
- **Lua 脚本部署**：脚本未预加载时首次执行走 EVAL + 加载，`DefaultRedisScript` 缓存 EVALSHA，NOSCRIPT 自动回退——需测试覆盖（D4）
- **对账/补偿误伤**：网络抖动被误判为占位失效、惰性修复误删 IN_PROGRESS → ownerToken 判别 + 按 `createdAt` 判龄（OQ3 超龄阈值 60s 可配置，≥ 2× TxService 事务超时 30s——结构性余量而非数学证明，D5）+ 进程内有界重试（OQ2，仅优化命中率）+ 对账窗口 ≥ 2× TTL 兜底。**误伤成本声明**：对账释放为**尽力而为**、非正确性路径——即便误删仍存活持有者的占位（持有者未提交、DB 复查暂不可见），持有者提交成功后后续同键重复请求由 `uk_user_idem` 收敛回原记录：最坏代价是占位早释 + 一次多余编号生成，**不产生第二条记录**
- **409 重试风暴**：客户端拿到 `Retry-After: 1` 后集中重试 → 键级幂等 + 有界等待天然限流；极端场景网关侧限速
- **指纹规范化漂移**：amount 字符串化规则（scale-2、`v1:` 前缀）一旦实现与规范不一致，全部同键请求误判 mismatch → golden test 固定 `"v1:123.45"` 等用例，规范写入 spec（D2）
- **REQUIRES_NEW 连接池压力**：并发提交时内外层各占一个连接 → 池容量按 2× 峰值并发预留；单用户单键场景实际并发有限
- **`DECIMAL(18,2)` 上限**：超大金额场景 → 银行申请单金额场景内可接受

## Open Questions

1. **编号格式权威性**：`BA-<yyyyMMdd>-<12位hex>` 是当前设计选择；若银行有既有申请编号规范（如柜面渠道前缀、分支码），需替换生成器——是否已有全行统一编号标准？
2. **请求字段扩展**：当前业务字段仅 `amount`；后续若增加申请类型、币种等字段，指纹覆盖范围与请求体 schema 如何演进？
3. **保留期与归档策略**：申请记录的保留期由业务/合规侧定（D8 假设不随 TTL 清理）；是否需要归档分层？归档后同键复用视为新申请，客户端是否可接受？