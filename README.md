# business-application-submission

基于 **Java 21 + Spring Boot 3.5** 的业务申请提交服务：已登录用户通过 REST API 提交业务申请，系统生成全局唯一申请编号并持久化（初始状态 `PENDING`），通过 **Redis 幂等占位 + MySQL 唯一约束兜底** 保证同一幂等键重复提交不产生重复申请。

本项目按 **OpenSpec（规格驱动开发）** 流程规划、实现与验收，变更工件位于 [`openspec/changes/add-business-application-submission/`](openspec/changes/add-business-application-submission/)。

---

## 功能特性

- **提交接口**：`POST /api/v1/business-applications`，请求体仅 `amount`，幂等键仅从 `Idempotency-Key` 请求头读取
- **访问控制**：HTTP Basic 无状态认证；未认证返回 `401` 且无登录重定向；`userId` 仅取自认证上下文（SecurityContext principal），请求体伪造的 `userId` 被忽略
- **金额校验**：`> 0`、最多两位小数（不静默舍入）、不超过 `DECIMAL(18,2)` 上限 `9999999999999999.99`
- **全局唯一申请编号**：`BA-<yyyyMMdd>-<12位十六进制>`（总长 24），`SecureRandom` 生成，冲突至多重试 3 次（含首次）
- **幂等提交**：`(user_id, idempotency_key)` 为幂等键，指纹为金额规范化后的 SHA-256；重放返回原申请（201），同键不同金额返回 `409 IDEMPOTENCY_PAYLOAD_MISMATCH`
- **并发与降级**：
  - Redis `IN_PROGRESS` 占位 + 有界等待（默认约 3s）后重查 DB
  - Redis 不可用时降级为 DB-only（`uk_user_idem` 唯一约束兜底）；`idem.redis.strict=true` 时返回 `503 IDEMPOTENCY_STORE_UNAVAILABLE`
  - 事务提交后回填 `DONE`（失败仅 WARN + 进程内有界重试，不影响 201 响应）
  - 超龄占位对账（`IdempotencyReconciler`）
- **统一错误响应**：固定 `{code, message}` 结构，500 不泄露 SQL / 堆栈
- **日志脱敏**：`userId` 保留前 4 位、`idempotencyKey` 保留前 8 位，其余以 `***` 掩码
- **全面测试**：134 个测试（单元 + 集成 + 端到端），覆盖 spec 全部 24 个场景，使用 Testcontainers 启动真实 MySQL 8.4 与 Redis

---

## 技术栈

| 组件 | 版本 / 说明 |
|---|---|
| Java | 21 |
| Spring Boot | 3.5.16（Web / Security / Data JPA / Data Redis / Validation） |
| 数据库 | MySQL 8.4 + Flyway 迁移（`V1__create_business_application.sql`） |
| 缓存 | Redis（幂等占位，TTL 默认 24h，Lua 脚本原子操作） |
| 测试 | JUnit 5 + Mockito + Testcontainers（MySQL 8.4 / Redis）+ `@WebMvcTest` / MockMvc |
| 构建 | Maven Wrapper（`./mvnw`，Maven 3.9.11） |
| 规格 | OpenSpec CLI（`openspec validate` / `openspec status`） |

---

## 目录结构

```
.
├── openspec/changes/add-business-application-submission/
│   ├── proposal.md            # 变更提案
│   ├── design.md              # 设计决策 D1–D8
│   ├── tasks.md               # 实施任务清单（25/26 已勾选，仅可选 1.3 未做）
│   └── specs/business-application-submission/spec.md   # 24 个验收场景
├── src/main/java/com/example/businessapplication/
│   ├── BusinessApplicationSubmissionApplication.java   # 启动入口
│   ├── web/                   # Controller、GlobalExceptionHandler、SecurityConfig
│   ├── service/               # ApplicationSubmitService（协调者）、ApplicationSubmitTxService（REQUIRES_NEW 事务）
│   ├── idempotency/           # IdempotencyGuard、IdempotencyReconciler、IdemProperties、Lua 脚本封装
│   ├── domain/                # BusinessApplication 实体、ApplicationStatus、ApplicationNoGenerator
│   ├── repository/            # Spring Data JPA 仓储
│   ├── dto/                   # 请求 / 响应 / 错误体
│   ├── exception/             # 业务异常
│   └── common/                # LogMasking 日志脱敏
├── src/main/resources/
│   ├── application.yml        # 默认配置 + dev / test 两个 profile
│   ├── db/migration/          # Flyway V1 建表脚本
│   └── scripts/               # read.lua / backfill.lua / release.lua
└── src/test/java/...          # 单元测试、集成测试、24 个 spec 场景端到端测试
```

---

## 快速开始

### 前置条件

- JDK 21
- Docker（运行 MySQL / Redis；跑测试时 Testcontainers 也需要 Docker daemon）

### 1. 启动依赖（MySQL 与 Redis）

> `dev` profile 默认连接 `localhost:3306/business_application`（`root/root`）与 `localhost:6379`。
> 若本机 3306 已被其他服务占用，可把项目 MySQL 映射到其他端口，并用环境变量覆盖连接地址。

```bash
# 专用 MySQL 8.4（宿主机 3306）
docker run -d --name ba-mysql -p 3306:3306 \
  -e MYSQL_DATABASE=business_application \
  -e MYSQL_ROOT_PASSWORD=root \
  mysql:8.4

# 专用 Redis
docker run -d --name ba-redis -p 6379:6379 redis:7-alpine
```

> 本机备注：原有 `mysql-local`（`/Users/aimeiyuan/mysql-docker`）已迁至宿主机 **3307**，3306 留给本项目 `ba-mysql`；Dify 栈使用内置 PostgreSQL，不受影响。

### 2. 启动应用

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH"

SPRING_PROFILES_ACTIVE=dev \
SPRING_SECURITY_USER_NAME=10001 \
SPRING_SECURITY_USER_PASSWORD='$2y$10$RlfjtYoRrCzUDucGUzaPruX9WVj3k7KpBDgFZPFEfg4MBKy/X51YC' \
./mvnw spring-boot:run
```

（`dev` profile 默认即 `jdbc:mysql://localhost:3306/business_application`、`root/root`、Redis `localhost:6379`；如 MySQL/Redis 不在默认地址，再用 `SPRING_DATASOURCE_URL` / `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` / `SPRING_DATA_REDIS_HOST` / `SPRING_DATA_REDIS_PORT` 覆盖。上面密码哈希对应明文 `secret`，请保留单引号避免 `$` 被 shell 展开。）

说明：

- **必须激活 `dev` profile**（或自行提供 `spring.datasource.*` / `spring.data.redis.*`）：`application.yml` 默认段没有数据源配置，直接启动会报 `Failed to configure a DataSource`。
- 启动时 Flyway 自动执行 `V1__create_business_application.sql` 建表，JPA `ddl-auto: validate` 校验实体映射。
- **认证用户名必须是数字**（如 `10001`）：Controller 用 `Long.parseLong(authentication.getName())` 解析 `userId`。主代码未定义 `UserDetailsService`，Spring Boot 默认用户名为 `user`，因此需通过 `SPRING_SECURITY_USER_NAME` / `SPRING_SECURITY_USER_PASSWORD` 覆盖（或自行注册 `UserDetailsService` Bean）。
- **密码必须填 BCrypt 哈希**：主代码注册了 `BCryptPasswordEncoder` Bean，Spring Boot 会把 `spring.security.user.password` 当作**已编码密码**直接比对；填明文（如 `secret`）会导致 Basic 认证始终 401。可用 `htpasswd -bnBC 10 "" secret` 生成哈希。

也可以先打包再运行：

```bash
./mvnw -DskipTests package
java -jar target/business-application-submission-0.0.1-SNAPSHOT.jar
```

### 3. 验证接口

```bash
curl -i -u 10001:secret \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-key-001' \
  -d '{"amount":100.00}' \
  http://localhost:8080/api/v1/business-applications
```

首次提交与同键同金额重放均返回 `201`：

```json
{
  "applicationNo": "BA-20261226-a1b2c3d4e5f6",
  "status": "PENDING",
  "amount": 100.00
}
```

---

## API 说明

### `POST /api/v1/business-applications`

**请求头**

| 请求头 | 必填 | 说明 |
|---|---|---|
| `Authorization` | 是 | HTTP Basic，用户名为数字 `userId` |
| `Idempotency-Key` | 是 | 1–64 字符，字符集 `[A-Za-z0-9._:-]`，大小写敏感、原样存储、不 trim |
| `Content-Type` | 是 | `application/json` |

**请求体**

```json
{ "amount": 100.00 }
```

`amount` 规则：必填、`> 0`、最多两位小数、不超过 `9999999999999999.99`。请求体中若携带 `userId` / `idempotencyKey` 等字段会被忽略（`@JsonIgnoreProperties(ignoreUnknown = true)`）。

**成功响应**：`201 Created`（首次与幂等重放同状态码、同响应体）

```json
{ "applicationNo": "BA-20261226-a1b2c3d4e5f6", "status": "PENDING", "amount": 100.00 }
```

**错误响应**：统一 `{ "code": "...", "message": "..." }`

| HTTP | `code` | 触发条件 |
|---|---|---|
| 400 | `AMOUNT_INVALID` | 金额缺失、为 0、为负、超过两位小数或超过上限 |
| 400 | `IDEMPOTENCY_KEY_REQUIRED` | 缺少 `Idempotency-Key` 或为空白 |
| 400 | `IDEMPOTENCY_KEY_INVALID` | 幂等键超长或含非法字符 |
| 401 | —（安全过滤器链） | 未认证或凭据错误，无 `Location` 重定向头 |
| 409 | `IDEMPOTENCY_PAYLOAD_MISMATCH` | 同键不同金额（指纹不一致） |
| 409 | `IDEMPOTENCY_IN_PROGRESS` | 同键请求正在处理且等待超时，响应头带 `Retry-After: 1` |
| 503 | `IDEMPOTENCY_STORE_UNAVAILABLE` | `idem.redis.strict=true` 且 Redis 不可达 |
| 500 | `INTERNAL_ERROR` | 编号重试耗尽（3 次均撞 `uk_application_no`）或数据库异常，固定文案不泄露细节 |

---

## 幂等与并发设计

```
请求到达
  │
  ├─ SecurityFilterChain：Basic 认证 → 取 userId；校验 Idempotency-Key 头；校验 amount
  │
  ├─ IdempotencyGuard.tryAcquire(userId, key, fingerprint)   # Redis Lua 原子占位
  │     ├─ ACQUIRED      → 进入内层事务（REQUIRES_NEW, timeout=30s）
  │     │                   ├─ 生成编号 + INSERT
  │     │                   ├─ uk_application_no 冲突 → 重新生成编号，至多 3 次（含首次）
  │     │                   ├─ 成功 → 事务提交 → guard.backfill(DONE)（失败仅 WARN + 有界重试）
  │     │                   └─ 失败 → guard.release(占位)，异常上抛
  │     ├─ EXISTING(DONE/IN_PROGRESS) → 同指纹重放 201 / 异指纹 409 / IN_PROGRESS 有界等待
  │     └─ UNAVAILABLE（Redis 不可用且非 strict）→ DB-only：先查 DB，再插入
  │
  └─ uk_user_idem 冲突 → 非事务内重查 DB：
        同指纹 → 201 原申请；异指纹 → 409 MISMATCH；
        暂查无 → 按 idem.db-only.wait-limit × 50ms 有界等待，超时 → 409 IN_PROGRESS（不落 500）
```

关键设计点：

- **指纹规范化**：`"v1:" + amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString()` 的 UTF-8 SHA-256（64 位小写 hex），因此 `100`、`100.0`、`100.00` 指纹相同。
- **Lua 原子脚本**：`read.lua` / `backfill.lua` / `release.lua`，`release.lua` 通过 `ownerToken` 校验避免误删他人重新取得的占位；`NOSCRIPT` 时自动重新加载脚本。
- **编号冲突识别**：兼容 `DuplicateKeyException` 以及 JPA 实际抛出的 `DataIntegrityViolationException`（cause 链含 MySQL 1062 / `Duplicate entry`），仅 `uk_application_no` 进入编号重试，`uk_user_idem` 进入 DB-only 收敛，其他约束错误原样抛出走 500。
- **事务边界**：外层协调者无 `@Transactional`；内层 `ApplicationSubmitTxService.submitInNewTransaction` 使用 `REQUIRES_NEW`，每轮编号重试都是独立新事务。

---

## 数据库表 `business_application`

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | `BIGINT UNSIGNED AUTO_INCREMENT` | 主键 |
| `application_no` | `VARCHAR(24)` | 申请编号，`UNIQUE uk_application_no` |
| `user_id` | `BIGINT UNSIGNED` | 归属用户 |
| `amount` | `DECIMAL(18,2)` | 申请金额 |
| `status` | `VARCHAR(16)` | 初始 `PENDING` |
| `idempotency_key` | `VARCHAR(64)` | 幂等键（与 `user_id` 组成 `UNIQUE uk_user_idem`） |
| `request_fingerprint` | `CHAR(64)` | 请求指纹 SHA-256 hex |
| `created_at` / `updated_at` | `DATETIME(3)` | 创建 / 更新时间 |

---

## 配置项

`src/main/resources/application.yml`：

| 配置 | 默认值 | 说明 |
|---|---|---|
| `server.port` | `8080` | 服务端口 |
| `spring.jpa.open-in-view` | `false` | 关闭 OSIV |
| `spring.flyway.enabled` | `true` | 启动自动迁移 |
| `idem.redis.ttl` | `24h` | `IN_PROGRESS` 占位与 `DONE` 结果共用 TTL |
| `idem.redis.strict` | `false` | `true` 时 Redis 不可达直接 503，不降级 |
| `idem.backfill.retry-limit` | `5` | 事务提交后回填 DONE 的进程内有界重试次数 |
| `idem.reconcile.older-than` | `60s` | 对账判龄阈值；**必须 ≥ 2× 事务超时 30s**，否则启动断言失败 |
| `idem.db-only.wait-limit` | `10` | DB-only 冲突收敛的有界等待次数（每次间隔 50ms） |

> **D5 启动断言**：`IdemProperties.@PostConstruct` 校验 `idem.reconcile.older-than ≥ 60s`，配置更小值会导致应用启动失败并提示 D5 不变式。

---

## 运行测试

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$PATH"

./mvnw test
```

- 需要 Docker daemon 在运行：`IntegrationTestBase` 通过 Testcontainers 启动单例 MySQL 8.4 与 Redis 容器（`testcontainers.reuse.enable=true` 跨测试类复用）。
- 当前测试规模：**134 个测试全部通过**（0 Failures / 0 Errors）。
- 4 个端到端场景测试类（`@SpringBootTest(webEnvironment=MOCK)` + `@AutoConfigureMockMvc` + 真实 Security 过滤器链）覆盖 spec 全部 24 个场景，`@DisplayName` 与 spec 的 `#### Scenario:` 标题一一对应：
  - `BusinessApplicationScenarioIntegrationTest`（18 个正常 / 校验 / 幂等 / 安全场景）
  - `ApplicationNoCollisionScenarioIntegrationTest`（编号碰撞重试与耗尽返回 500）
  - `BusinessApplicationFaultScenarioIntegrationTest`（失败重试、回滚释放占位、DB 异常、DB-only 收敛三分支）
  - `StrictModeRedisUnavailableScenarioIntegrationTest`（strict 模式 503）

---

## OpenSpec 工作流

本项目使用 OpenSpec 管理规格与任务：

```bash
openspec validate add-business-application-submission --strict
openspec status --change add-business-application-submission
```

当前状态：`tasks.md` 已勾选 **25 / 26** 项（仅可选任务 1.3「引入 Lombok / MapStruct」按计划保持未勾选）；4/4 规划工件完整，24 个 spec 场景全部有对应测试。

---

## 已知注意事项

- `IdempotencyReconciler.reconcile()` 标注了 `@Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")`，但当前主代码**未启用 `@EnableScheduling`**，因此定时对账不会自动触发，仅可手动或通过测试调用；如需自动对账需在配置类上补充 `@EnableScheduling`。
- 主代码未定义生产用 `UserDetailsService`，运行 `dev` profile 时请用 `SPRING_SECURITY_USER_NAME`（数字）/ `SPRING_SECURITY_USER_PASSWORD`（**BCrypt 哈希**，因主代码注册了 `BCryptPasswordEncoder`）覆盖默认用户，或自行接入认证体系。
- 默认 `idem.redis.strict=false` 时 Redis 不可达应用仍可启动并退化为 DB-only 路径；生产环境如需快速失败可设为 `true`。
- 本仓库为演示 / 验证用途，未附带生产部署脚本与许可证文件。
