# Spec Delta: business-application-submission

## Purpose

定义业务申请提交能力的行为契约：已登录用户通过 REST API 提交业务申请，系统生成全局唯一申请编号并持久化申请记录（初始状态 `PENDING`），申请归属登录用户，且通过幂等控制保证同一幂等键重复提交不产生重复申请。

## ADDED Requirements

### Requirement: 已登录用户提交业务申请

系统 SHALL 提供 `POST /api/v1/business-applications` 端点，接受携带金额（`amount`，必填）与 `Idempotency-Key` 请求头的 JSON 请求体。幂等键**仅从请求头读取**；请求体中的同名字段 SHALL 被忽略。键长度 1–64 字符，字符集 `[A-Za-z0-9._:-]`，大小写敏感、原样存储。已通过认证的用户提交合法申请时，系统 SHALL 返回 HTTP 201，响应体包含 `applicationNo`、`status`（初始为 `PENDING`）、`amount`。未认证用户提交时 SHALL 被拒绝，返回 HTTP 401。提交用户的 `userId` SHALL 仅取自认证上下文（SecurityContext principal），不接受请求参数传入。

#### Scenario: 提交成功

- **WHEN** 已认证用户以合法金额与新的 `Idempotency-Key` 提交申请
- **THEN** 返回 HTTP 201
- **AND** 响应体包含 `applicationNo`、`status` = `PENDING`、提交的 `amount`
- **AND** 数据库中存在对应申请记录

#### Scenario: 未认证用户被拒绝

- **WHEN** 未携带有效认证凭据的用户提交申请
- **THEN** 返回 HTTP 401
- **AND** 不产生任何申请记录

#### Scenario: 幂等键缺失

- **WHEN** 已认证用户提交申请但未携带 `Idempotency-Key` 请求头（或为空白）
- **THEN** 返回 HTTP 400，错误码 `IDEMPOTENCY_KEY_REQUIRED`
- **AND** 不产生申请记录

#### Scenario: 幂等键格式非法

- **WHEN** 已认证用户提交的 `Idempotency-Key` 超过 64 字符或含 `[A-Za-z0-9._:-]` 之外的字符
- **THEN** 返回 HTTP 400，错误码 `IDEMPOTENCY_KEY_INVALID`
- **AND** 不产生申请记录

### Requirement: 申请金额必须大于 0

系统 SHALL 校验请求中的金额：`amount` 缺失（null）、等于 0 或小于 0 时拒绝请求；超过两位小数 SHALL **直接拒绝（不静默舍入）**；超过 `DECIMAL(18,2)` 技术上限 9999999999999999.99 亦拒绝——统一返回 HTTP 400 及错误码 `AMOUNT_INVALID`。金额经 scale-2 字符串规范化后参与指纹计算，`100`、`100.0`、`100.00` SHALL 得到相同指纹（D2）。

#### Scenario: 金额缺失

- **WHEN** 已认证用户提交申请且 `amount` 为 null 或未提供
- **THEN** 返回 HTTP 400，错误信息指出金额字段缺失或非法
- **AND** 不产生申请记录

#### Scenario: 金额为零

- **WHEN** 已认证用户提交申请且 `amount` = 0
- **THEN** 返回 HTTP 400
- **AND** 不产生申请记录

#### Scenario: 金额为负数

- **WHEN** 已认证用户提交申请且 `amount` < 0
- **THEN** 返回 HTTP 400
- **AND** 不产生申请记录

#### Scenario: 金额超两位小数被拒绝

- **WHEN** 已认证用户提交申请且 `amount` 小数位超过两位（如 `100.999`）或超过上限 9999999999999999.99
- **THEN** 返回 HTTP 400，错误码 `AMOUNT_INVALID`
- **AND** 不发生静默舍入，不产生申请记录

### Requirement: 申请编号全局唯一

每条成功创建的申请 SHALL 获得格式为 `BA-<yyyyMMdd>-<12位十六进制随机段>` 的申请编号（总长 24 字符，如 `BA-20261225-a1b2c3d4e5f6`），该编号在数据库层面全局唯一（唯一约束），随机段 SHALL 由密码学安全随机源（`SecureRandom`）生成 6 字节后取十六进制。并发创建导致编号冲突时，系统 SHALL 重试生成——**至多尝试 3 次（含首次）**：违反的约束为 `uk_application_no` 时重新生成编号重试；违反 `uk_user_idem` 时走幂等分支（D4/D6），不占用编号重试。3 次尝试均碰撞 `uk_application_no` 时 SHALL 返回 HTTP 500 `INTERNAL_ERROR`；正常路径不向调用方暴露冲突错误。

#### Scenario: 编号格式与唯一性

- **WHEN** 任意申请创建成功
- **THEN** 其 `applicationNo` 匹配格式 `BA-<yyyyMMdd>-<12位十六进制随机段>`（总长 24 字符）
- **AND** 全表中该编号唯一

#### Scenario: 并发冲突时重试

- **WHEN** 两个并发请求生成的随机编号段碰撞（违反 `uk_application_no` 唯一约束）
- **THEN** 失败方重新生成编号并再次提交（含首次至多 3 次尝试）
- **AND** 两个请求最终都创建成功且编号不同
- **AND** 补充断言：受控碰撞使 3 次尝试均碰撞 `uk_application_no` 时，请求返回 HTTP 500 `INTERNAL_ERROR`

### Requirement: 幂等提交不产生重复申请

幂等判定依据 SHALL 为 `(user_id, idempotency_key)`，指纹仅覆盖业务字段；「Redis 第一道 + DB `uk_user_idem` 真相源」双层结构。

判定规则：

- `DONE` + 同指纹 → 重放：201 原申请
- `DONE` + 不同指纹 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`
- `IN_PROGRESS` → 有界等待后查 DB：存在 → 201；查无 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`
- TTL 过期/Redis 异常 → DB-only 降级；strict 模式不可达 → 503 `IDEMPOTENCY_STORE_UNAVAILABLE`
- DB-only `uk_user_idem` 冲突 → 重查比对指纹：同 → 201 原申请，异 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`；暂查无 → 有界等待，超时 → 409 `IDEMPOTENCY_IN_PROGRESS`（不落 500）

#### Scenario: 重复提交返回原申请

- **WHEN** 同一用户以相同 `Idempotency-Key` 与相同金额第二次提交合法申请
- **THEN** 返回 HTTP 201，响应体与首次申请相同（相同 `applicationNo`、`status`、`amount`）
- **AND** 数据库中该用户该幂等键仅一条记录

#### Scenario: 不同幂等键创建不同申请

- **WHEN** 同一用户以不同 `Idempotency-Key` 提交两次合法申请
- **THEN** 两条申请记录均创建成功，`applicationNo` 不同

#### Scenario: 并发重复提交只创建一条

- **WHEN** 同一用户以相同 `Idempotency-Key` 并发提交两个请求
- **THEN** 最终只创建一条申请记录
- **AND** 两个请求返回相同的 `applicationNo`

#### Scenario: 失败后以相同幂等键重试成功

- **WHEN** 首次提交因数据库异常失败，随后以相同 `Idempotency-Key` 重试
- **THEN** 重试请求创建申请成功，返回 HTTP 201

#### Scenario: 同键不同金额返回 409

- **WHEN** 同一用户以相同 `Idempotency-Key` 但不同 `amount` 再次提交
- **THEN** 返回 HTTP 409，错误码 `IDEMPOTENCY_PAYLOAD_MISMATCH`
- **AND** 不创建新申请记录，原申请不被覆盖

#### Scenario: 原记录处理中有界等待后返回原结果

- **WHEN** 原请求占位符处于 `IN_PROGRESS`，同键第二个请求到达后在有界等待窗口内原记录提交至 DB
- **THEN** 第二个请求返回 HTTP 201，携带原申请的 `applicationNo`

#### Scenario: 有界等待超时返回 409

- **WHEN** 同键第二个请求有界等待（约 3s）超时仍未在 DB 中找到原记录
- **THEN** 返回 HTTP 409，错误码 `IDEMPOTENCY_IN_PROGRESS`
- **AND** 响应携带 `Retry-After: 1`

#### Scenario: TTL 过期后 DB 兜底

- **WHEN** 原记录的 Redis 占位符因 TTL 过期被清除，同一用户以相同 `Idempotency-Key` 与相同金额再次提交
- **THEN** DB `uk_user_idem` 唯一约束兜底生效，返回原申请的 `applicationNo`
- **AND** 不创建新记录

#### Scenario: DB-only 并发冲突收敛到原结果

- **WHEN** 同键第二个请求因 Redis 降级走 DB-only 路径，INSERT 命中 `uk_user_idem` 冲突（胜方尚未提交，重查暂时无记录）
- **THEN** 败方经有界等待后重查：胜方已提交且指纹一致 → 返回 HTTP 201 携带原申请
- **AND** 指纹不一致 → 409 `IDEMPOTENCY_PAYLOAD_MISMATCH`
- **AND** 超时尚未查到 → 409 `IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`
- **AND** 不得落入 500 `INTERNAL_ERROR` 兜底

#### Scenario: strict 模式 Redis 不可达返回 503

- **WHEN** `idem.redis.strict=true` 且 Redis 不可达，已认证用户提交申请
- **THEN** 返回 HTTP 503，错误码 `IDEMPOTENCY_STORE_UNAVAILABLE`

### Requirement: 申请归属取自服务端认证上下文

申请记录的 `user_id` SHALL 取自服务端认证上下文，而非请求参数。请求体或请求参数中伪造的 `userId` SHALL 被忽略，不影响申请归属。用户 SHALL 只能以自己身份提交申请。

#### Scenario: 请求参数篡改 userId 被忽略

- **WHEN** 已认证用户 A 在请求体中携带 `userId` = B 提交申请
- **THEN** 申请创建成功
- **AND** 记录的 `user_id` 为 A（服务端认证上下文）

#### Scenario: 幂等键按用户隔离

- **WHEN** 用户 A 与用户 B 使用相同的 `Idempotency-Key` 各自提交申请
- **THEN** 两人各创建一条申请记录，互不冲突

### Requirement: 事务与异常处理

申请创建 SHALL 在单数据库事务内完成（内层事务服务 `REQUIRES_NEW`，编号冲突重试的每轮均为独立新事务）：申请记录写入失败（数据库异常）时 SHALL 释放幂等占位并返回 HTTP 5xx 错误（错误码 `INTERNAL_ERROR`），不返回成功。Redis 占位符回填 SHALL 严格在事务提交之后执行；回填失败时请求 SHALL 仍返回 HTTP 201，并以 WARN 日志 + 进程内有界重试补偿，Redis 占位符与申请记录之间 SHALL 靠 DB 真相源保持最终一致。

#### Scenario: 数据库异常不返回成功

- **WHEN** 申请记录写入过程中发生数据库异常
- **THEN** 返回 HTTP 5xx 错误响应
- **AND** 数据库与响应中均无成功的申请结果

#### Scenario: 回滚后释放幂等占位

- **WHEN** 某次提交因数据库异常回滚
- **THEN** 该 `(user_id, idempotency_key)` 的幂等占位被释放
- **AND** 后续以相同幂等键的提交可正常创建