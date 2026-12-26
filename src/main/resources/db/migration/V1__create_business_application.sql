-- V1: business_application 表（design.md D2 表设计 / D3 编号策略）
--
-- 编号格式：BA-<yyyyMMdd>-<12位小写hex>，如 BA-20261225-a1b2c3d4e5f6
-- 长度核算：3 + 8 + 1 + 12 = 24，恰好占满 VARCHAR(24)
-- 随机段由 SecureRandom 生成 6 字节（48 位空间）后 hex 编码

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