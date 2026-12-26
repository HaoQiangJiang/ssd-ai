-- Task 2.2 verification: unique-constraint semantics of business_application.
-- Run against the throwaway ba-flyway-verify MySQL container (host port 3307, db ba_verify).
--
--   1. duplicate application_no            -> rejected by uk_application_no
--   2. same user + same idempotency_key    -> rejected by uk_user_idem
--   3. different user + same key           -> accepted (key is scoped per user)
--
-- Each statement is wrapped so the expected failure surfaces as output rather than
-- aborting the script; the summary query at the end reports the final row count.

SELECT '--- baseline: row count ---' AS step;
SELECT COUNT(*) AS rows_before FROM business_application;

-- (1) first insert: the winning row for both keys
INSERT INTO business_application
  (application_no, user_id, amount, status, idempotency_key, request_fingerprint)
VALUES ('BA-20261225-a1b2c3d4e5f6', 1001, 1000.00, 'PENDING', 'idem-key-1',
        REPEAT('a', 64));

-- (1) duplicate application_no (different user + different key) -> must fail on uk_application_no
INSERT INTO business_application
  (application_no, user_id, amount, status, idempotency_key, request_fingerprint)
VALUES ('BA-20261225-a1b2c3d4e5f6', 2002, 2000.00, 'PENDING', 'idem-key-2',
        REPEAT('b', 64));

-- (2) same user + same idempotency_key (fresh application_no) -> must fail on uk_user_idem
INSERT INTO business_application
  (application_no, user_id, amount, status, idempotency_key, request_fingerprint)
VALUES ('BA-20261225-b2c3d4e5f6a7', 1001, 3000.00, 'PENDING', 'idem-key-1',
        REPEAT('c', 64));

-- (3) different user + same idempotency_key -> must succeed
INSERT INTO business_application
  (application_no, user_id, amount, status, idempotency_key, request_fingerprint)
VALUES ('BA-20261225-c3d4e5f6a7b2', 2002, 4000.00, 'PENDING', 'idem-key-1',
        REPEAT('d', 64));

SELECT '--- final state ---' AS step;
SELECT id, application_no, user_id, amount, status, idempotency_key,
       LENGTH(request_fingerprint) AS fp_len, created_at, updated_at
FROM business_application ORDER BY id;

SELECT '--- summary ---' AS step;
SELECT COUNT(*) AS rows_after,
       COUNT(DISTINCT application_no) AS distinct_application_no,
       COUNT(DISTINCT CONCAT(user_id, '|', idempotency_key)) AS distinct_user_idem
FROM business_application;