# Proposal: 业务申请提交模块

## Why

银行客户目前无法通过系统在线提交业务申请——没有提交入口、没有申请记录、没有申请编号，重复提交还会产生重复数据。需要新增"业务申请提交"模块：已登录用户提交申请后生成全局唯一申请编号并持久化（初始状态 `PENDING`），并通过幂等控制保证同一请求重复提交不产生重复申请。

## What Changes

- 新增 REST API：已登录用户提交业务申请（`POST /api/v1/business-applications`），请求携带金额与幂等键
- 新增 MySQL 表 `business_application`：持久化申请记录，含唯一申请编号列与 `(user_id, idempotency_key)` 唯一约束
- 新增申请编号生成策略：格式 `BA-<yyyyMMdd>-<12位 hex>`（`SecureRandom` 6 字节），全局唯一，冲突时重试
- 新增幂等控制：Redis 幂等键缓存（第一道拦截）+ DB 唯一约束兜底；重复请求返回原申请结果而非新建
- 新增访问控制：未登录返回 401；申请归属人取自服务端认证上下文（防请求参数篡改）
- 新增统一错误处理：金额校验（> 0 且 ≤ 2 位小数，上限 DECIMAL(18,2) 技术上限、不舍入）、DB 异常不返回成功、幂等冲突返回原申请
- 新增测试验收标准：JUnit 5 覆盖全部正常与异常场景

## Capabilities

### New Capabilities

- `business-application-submission`: 业务申请提交能力。涵盖提交 API 契约、金额校验、唯一申请编号生成、幂等提交、事务边界、访问控制与错误处理，以及每个场景的验收标准。

### Modified Capabilities

无——主 `openspec/specs/` 目录当前为空，本变更为全新增量。

## Impact

- **新增模块（本次仅规划，不含实现代码）**
  - Controller / Service / Repository / 申请编号生成器 / 幂等组件 / 全局异常处理器
- **数据库**：MySQL 新表 `business_application`
- **中间件**：Redis（幂等键缓存，TTL 可配置 `idem.redis.ttl`，默认 ~24h；严格模式 `idem.redis.strict`）
- **技术栈约束**：Java 21、Spring Boot、MySQL、Redis、JUnit 5