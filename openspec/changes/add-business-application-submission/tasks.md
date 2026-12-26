# Tasks: add-business-application-submission

实现顺序按分组展开：脚手架 → 数据层 → 幂等 → 领域服务 → API → 安全 → 测试。每个任务附带验证方式；测试任务跟随各自实现分组（集成测试与场景映射独立成组）。

## 1. 项目脚手架与构建

- [x] 1.1 创建 Spring Boot 项目骨架（Java 21、Maven 或 Gradle）：`spring-boot-starter-web`、`spring-boot-starter-data-jpa`（或 `spring-boot-starter-jdbc`）、`spring-boot-starter-validation`、`spring-boot-starter-security`、`spring-boot-starter-data-redis`、`flyway-core`、`flyway-mysql`、`mysql-connector-j`、`spring-boot-starter-test`、Testcontainers（MySQL + Redis）
  - 验证：`./mvnw clean package`（或 `./gradlew build`）编译通过，应用可启动（H2/test profile 除外，见 1.2）
- [x] 1.2 配置 `application.yml`（dev/test 双 profile：数据源、Redis、Flyway、Jackson 时间格式）与 Testcontainers 支撑（`@ServiceConnection` 或 testcontainers 组合基类）
  - 验证：测试 profile 下应用上下文可加载，Testcontainers 能拉起 MySQL 8 与 Redis 7 容器
- [ ] 1.3 （可选）引入 Lombok / MapStruct 等项目级依赖并确认注解处理器生效
  - 验证：编译期生成物正常（无 lombok 依赖时跳过）

## 2. 数据库迁移

- [x] 2.1 编写 Flyway 迁移 `V1__create_business_application.sql`：按 design.md D2/D3 建表（含 `application_no VARCHAR(24)` 并以 DDL 注释说明 `BA-<yyyyMMdd>-<12hex>` 格式、`request_fingerprint CHAR(64) NOT NULL`、`uk_application_no`、`uk_user_idem`、`DECIMAL(18,2) amount`、`status` 默认 `PENDING`、`created_at`/`updated_at`）
  - 验证：`flyway:migrate` 成功；`SHOW CREATE TABLE business_application` 确认两个唯一索引存在
- [x] 2.2 迁移后手工插入/脚本验证唯一约束语义：重复 `application_no` 被拒、重复 `(user_id, idempotency_key)` 被拒、不同用户同 `idempotency_key` 均通过
  - 验证：三次 INSERT 的约束行为与预期一致（可并入 8.x 集成测试）

## 3. 数据层与领域模型

- [x] 3.1 实现实体 `BusinessApplication`（字段：id、applicationNo、userId、amount、status、idempotencyKey、requestFingerprint、createdAt、updatedAt）与枚举 `ApplicationStatus`（初始仅 `PENDING`）
  - 验证：实体映射与表列一致（启动时 JPA/Flyway schema 校验或 2.1 对照）
- [x] 3.2 实现仓储 `BusinessApplicationRepository`：`save`、`findByUserIdAndIdempotencyKey`（幂等分支命中后须比对 `requestFingerprint`：一致 → 201 replay；不一致 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`，见 D2）、`existsByApplicationNo`
  - 验证：单元测试（Testcontainers 真实 DB）三个方法行为正确，含 `uk_user_idem` 命中查询与指纹比对
- [x] 3.3 实现 `ApplicationNoGenerator`：`BA-<yyyyMMdd>-<12hex>`（总长 24 字符；`SecureRandom` 6 字节 hex），暴露 `generate()` 与冲突重试语义（供 service 层调用，至多尝试 3 次含首次，OQ5，见 D3）
  - 验证：单元测试——格式正则匹配、同日两次生成不同、`SecureRandom` 可注入（测试可控碰撞）

## 4. 幂等层（Redis）

- [x] 4.1 实现 `IdempotencyGuard`（Redis）与三个 Lua 脚本（design.md D4）：`SET idem:{userId}:{key} <placeholder> NX EX <ttl>` 占位，值为 JSON 两态——`{"status":"IN_PROGRESS","ownerToken":"<16字节 hex>","fingerprint":"...","createdAt":"<ISO-8601>"}` 与 DONE 态 `{"status":"DONE","applicationNo":"...","fingerprint":"...","createdAt":"<ISO-8601>"}`（两态均含 `createdAt`，供对账判龄，OQ3；**DONE 态无 ownerToken**）；脚本 `read.lua`（单键 GET，防读-判竞态）、`backfill.lua`（GET → 比对 ownerToken → SET DONE）、`release.lua`（GET → 比对 ownerToken → DEL；**现值为 DONE 态（缺 ownerToken）→ 跳过不 DEL**，保护已回填结果不被迟到的释放误删）；`DefaultRedisScript` 预加载（EVALSHA 缓存），NOSCRIPT 自动回退 EVAL 并重载
  - 验证：单元测试（embedded Redis 或 Testcontainers Redis）——首次占位成功、重复占位读得 IN_PROGRESS、DONE 态读得 applicationNo+指纹、两态均含 `createdAt`、backfill/release 仅在 ownerToken 匹配时生效（不误删他人占位）、**backfill/release 遇 DONE 态（缺 ownerToken）跳过——不写不删**、NOSCRIPT 回退路径
- [x] 4.2 Redis 降级与严格模式（D4）：连接超时/宕机时该请求降级为 DB-only 路径（快速探活仍异常则直连 DB，靠 `uk_user_idem` 拦截重复，正确性不降级，日志 WARN）；`idem.redis.strict=true` 时 Redis 不可达直接 503 `IDEMPOTENCY_STORE_UNAVAILABLE`（默认 false）
  - 验证：单元测试模拟 Redis 异常——降级模式下流程继续走 DB 兜底、strict 模式下返回 503
- [x] 4.3 配置项落地（D4/D5/D8）：`idem.redis.ttl`（默认 ~24h）、`idem.redis.strict`（默认 false）、`idem.backfill.retry-limit`（回填补偿重试上限，OQ2）、`idem.reconcile.older-than`（对账超龄阈值，默认 60s，OQ3；**须 ≥ 2× TxService 事务超时 30s**，D5 不变式）、`idem.db-only.wait-limit`（DB-only 有界等待上限，默认 10 次，OQ4）纳入 `application.yml`；占位与 DONE 结果共用同一 TTL；TxService `timeout = 30` 为注解硬编码、**不入配置项**（仍是五项）
  - 验证：配置绑定测试/启动检查——五项配置可读且默认值正确、TTL 生效于 SET EX、**启动断言 `older-than ≥ 2×30s` 成立**（违反则启动失败并提示 D5 不变式）
- [x] 4.4 回填失败补偿——进程内有界重试（D4/OQ2）：`backfill.lua` 异常（键被逐出、Redis 抖动）→ WARN 日志 + 投递**进程内有界重试**（短退避，上限 `idem.backfill.retry-limit`；达上限再记 WARN 后放弃，不无限循环）。定位：仅优化 Redis 命中率、非正确性路径——DB 是真相源，重试丢失后的重复请求由 DB 兜底拦截；内存态进程重启可丢失（可接受），第一版不引入 Outbox/MQ；不影响本次响应（仍返回 201，申请已落库）
  - 验证：单元测试——模拟 backfill 失败，确认重试任务被投递、达重试上限记 WARN 后放弃、响应仍 201
- [x] 4.5 对账定时任务（D4/D8/OQ3）：低频任务，以占位 JSON 的 `createdAt` 判龄（超龄阈值 `idem.reconcile.older-than`，默认 60s）。处理规则——超龄且 **DB 无记录** 才动手：`IN_PROGRESS` → 按 ownerToken 释放（**释放前紧邻 `release.lua` 执行时对每个候选键重查 `(userId, key)`**，把"扫描→DEL"窗口从任务级压到毫秒级，design.md D4）；DB 有记录但 Redis 缺失（TTL 过期/被逐出）→ 惰性重建 `DONE` 占位。不清理：未超龄的活跃请求、已存在的 `DONE` 结果、他人重新取得的占位（ownerToken 判别）。回看窗口 ≥ 2× TTL（48h）
  - 验证：单元/集成测试——超龄 IN_PROGRESS 且 DB 无记录被释放；超龄 + DB 有记录 + Redis 缺失 → 重建 DONE；在途（未超龄）占位、DONE 结果与他人占位不被误伤；**DONE 态候选（缺 ownerToken）经 release.lua no-op 不被删**；**DB 重查发生在 Lua 释放执行前**（注入延迟断言调用时序）

## 5. 申请提交服务（核心）

- [x] 5.1 实现双 bean 提交结构（design.md D5）：外层协调者 `ApplicationSubmitService.submit(userId, amount, idempotencyKey)`（无 `@Transactional`）编排全流程——指纹计算（D2）→ Redis 占位/`read.lua` 读取 → `DONE` 同指纹查原记录返回（replay）/异指纹 409 → `IN_PROGRESS` 走 5.4 有界等待 → 未占位则经跨 bean 代理注入调用内层 `ApplicationSubmitTxService`（`REQUIRES_NEW`，禁止 self-inject）完成编号生成+INSERT
  - 验证：单元测试（mock 幂等守卫与事务服务）——首提创建、replay 返回原 applicationNo、同键异指纹 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`、指纹等价 `100`/`100.0`/`100.00` 同指纹（OQ1）、协调者自身不加事务
- [x] 5.2 实现唯一键冲突判别（在协调者内捕获，不进全局处理器）：**异常族路由（design.md D5）**——`DuplicateKeyException`（1062）、`CannotAcquireLockException`（1205/3572）、`DeadlockLoserDataAccessException`（1213）、`QueryTimeoutException`（1317）四族进判别流程（并发方撞胜者未提交重复键时可能表现为锁等待/死锁/语句超时而非立即 1062），其余 `DataAccessException` 走全局兜底 500；`DuplicateKeyException` 按唯一键名判别（解析 message/SQLState + constraint name；后三族无键名时以重查结果为准）——违反 `uk_application_no` → 重新生成编号，每轮独立新事务重试，**至多尝试 3 次含首次（OQ5）**，3 次均碰撞 → 500 `INTERNAL_ERROR`；违反 `uk_user_idem`（或后三族）→ **DB-only 收敛分支（OQ4，不进编号重试）**：重查 `(userId, key)` 原记录（**TxService 事务外 + 主库**）——同指纹 → 返回原申请（201 同体）；异指纹 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`；暂查不到 → 有界等待（每 50ms 重查，上限 `idem.db-only.wait-limit`，默认 10 次 ≈ 500ms），超时仍无 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`；**不得落 500**（异常族路由 + 三分支共同穷尽合法终态）
  - 验证：单元测试——两键名分别路由到重试/收敛分支；**注入 `CannotAcquireLockException`（1205）/ `QueryTimeoutException` → 断言进收敛分支（重查→有界等待）而非 500**；编号 3 次碰撞 → 500 `INTERNAL_ERROR`；DB-only 三分支（replay / mismatch / 等待超时 409+`Retry-After`）逐一断言；集成测试——真实唯一约束触发（对应 spec「DB-only 并发冲突收敛到原结果」与编号冲突场景补充断言）
- [x] 5.3 实现占位生命周期与事务边界（design.md D4）：TxService 返回后由协调者显式经 `backfill.lua` 回填 `DONE`（严格晚于 TxService 返回，不用 afterCommit 回调；ownerToken 不匹配则跳过写入，回填失败→WARN + 进程内有界重试仍返回 201，见 4.4）；DB 异常回滚后经 `release.lua` 释放占位（同样 ownerToken 判别，防误删他人占位）
  - 验证：集成测试——DB 异常注入后占位被释放、相同键重试成功返回 201（对应 spec「失败后以相同幂等键重试成功」）；回填失败仅 WARN 不影响响应
- [x] 5.4 实现 `IN_PROGRESS` 有界等待（design.md D4/D6）：第二请求读到 `IN_PROGRESS` 时轮询 DB 查原记录，上限 ~3s、退避 50/100/200ms + jitter——查到 → 返回原结果（201 同体）；查不到 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`。注意此为 **Redis 占位 IN_PROGRESS 路径**——DB-only `uk_user_idem` 冲突的有界等待是 5.2 中更短的一档（OQ4），两者勿混淆
  - 验证：集成测试——两个并发线程相同键提交，最终仅一条记录且两请求返回相同 applicationNo（对应 spec「并发重复提交只创建一条」「有界等待后返回 201」）；超时分支 409

## 6. API 层

- [x] 6.1 定义请求/响应 DTO：`SubmitBusinessApplicationRequest`（`amount`：`@NotNull @DecimalMin(value="0", inclusive=false)` + `@Digits(integer=16, fraction=2)` 拦超两位小数（OQ1：直接 400 `AMOUNT_INVALID`，不舍入；上限为 DECIMAL(18,2) 技术上限 9999999999999999.99），BigDecimal）、`SubmitBusinessApplicationResponse`（applicationNo、status、amount）；请求体含 `userId` 或 `idempotencyKey` 字段时不映射（均忽略，键只认请求头，design.md D1）
  - 验证：DTO 校验单元测试（金额 null / 0 / 负数 / 合法值 / 超两位小数 `100.005` 被拒 / `100.0`、`100.00` 与 `100` 等价合法）
- [x] 6.2 实现 `BusinessApplicationController`：`POST /api/v1/business-applications`，从 SecurityContext principal 取 userId 并显式传参给 service（Service 不依赖 `SecurityContextHolder`，design.md D7）；读 `Idempotency-Key` 请求头并校验——缺失 → 400 `IDEMPOTENCY_KEY_REQUIRED`，非法（1–64 字符、`[A-Za-z0-9._:-]`）→ 400 `IDEMPOTENCY_KEY_INVALID`（D1），合法调用 service，返回 201
  - 验证：`@WebMvcTest`——201 响应体、请求头缺失/非法各自 400 错误码、请求体 userId 与 idempotencyKey 被忽略
- [x] 6.3 实现全局异常处理 `@RestControllerAdvice`，对齐 design.md D6 错误契约表：`MethodArgumentNotValidException` → 400 `AMOUNT_INVALID`、键校验异常 → 400 `IDEMPOTENCY_KEY_REQUIRED`/`IDEMPOTENCY_KEY_INVALID`、`IdempotencyInProgressException` → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`、payload 不匹配 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`、Redis strict 模式宕机 → 503 `IDEMPOTENCY_STORE_UNAVAILABLE`、兜底 `DataAccessException` → 500 `INTERNAL_ERROR`（不暴露堆栈）；5.2 编号重试耗尽抛出的应用异常同样映射 500 `INTERNAL_ERROR`（OQ5）；注意 5.2 的 `DuplicateKeyException` 本身在协调者内消化，不进全局处理器
  - 验证：`@WebMvcTest` 或集成测试——逐条对照 D6 契约表断言状态码、错误码与响应头
- [x] 6.4 实现 DONE 重放响应（design.md D6 定论）：同键同指纹命中 `DONE` → 按原 applicationNo 返回原申请，201 同体（与首次提交响应一致）
  - 验证：controller 测试断言重放分支为 201 且响应体与首次一致

## 7. 安全与访问控制

- [x] 7.1 配置 Spring Security：`/api/v1/business-applications` 要求 `authenticated()`；未认证返回 401（无重定向）；配置测试用认证（Basic 或 JWT stub）
  - 验证：集成测试——无凭据 POST → 401、带凭据 → 201
- [x] 7.2 归属写入与日志掩码（design.md D7）：userId 仅从 SecurityContext principal 取并显式传参给 service（请求体 `userId` 不参与写入）；日志掩码 userId（前 4 字符 + `***`）与 idempotencyKey（前 8 字符 + `***`）
  - 验证：集成测试——用户 A 请求体携带 `userId`=B，落库 `user_id`=A（对应 spec「请求参数篡改 userId 被忽略」）；A/B 同幂等键各建一条（对应「幂等键按用户隔离」）；日志断言不出现明文 userId/idempotencyKey

## 8. 集成测试与场景验收

- [ ] 8.1 搭建集成测试基座：Testcontainers（MySQL + Redis）、`@SpringBootTest` + `MockMvc`/`TestRestTemplate`、每用例独立幂等键与用户
  - 验证：基座跑通一个冒烟用例（合法提交 → 201 + DB 记录）
- [ ] 8.2 spec 场景全量映射（对照 `specs/business-application-submission/spec.md`，逐场景断言，共 24 个）：
  - 提交成功（4）：首次提交 201 / 未认证 401 / 键缺失 400 `IDEMPOTENCY_KEY_REQUIRED` / 键非法 400 `IDEMPOTENCY_KEY_INVALID`
  - 金额（4）：金额缺失 / 金额为零 / 金额为负 / 金额超两位小数被拒 400 `AMOUNT_INVALID`（OQ1）
  - 编号（2）：编号格式 `BA-<yyyyMMdd>-<12hex>` 与唯一性 / 并发冲突重试（补充断言：至多 3 次含首次、3 次均碰撞 → 500 `INTERNAL_ERROR`，OQ5）
  - 幂等（10）：重复提交返回原申请 / 不同幂等键创建不同申请 / 并发重复只建一条 / 失败后同键重试成功 / 同键不同金额 409 `IDEMPOTENCY_PAYLOAD_MISMATCH` / 有界等待后返回 201 同体 / 等待超时 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After` / Redis TTL 过期 DB 兜底 / DB-only 并发冲突收敛到原结果（OQ4：replay / mismatch / 等待超时 409 三分支）/ strict 模式 Redis 宕机 503
  - 归属（2）：userId 篡改被忽略 / 幂等键按用户隔离
  - 事务（2）：DB 异常不返回成功 / 回滚释放占位
  - 验证：24 个场景全部有对应测试方法且通过（`./mvnw test` 全绿）；测试命名与场景一一对应便于追溯
- [ ] 8.3 运行 `openspec validate add-business-application-submission --strict` 与 `openspec status`，确认 change 工件与 spec 一致
  - 验证：validate 通过、无 lint 警告