-- ============================================================
-- 应急：把配置台 ADMIN 账号重置为临时口令 admin
--
-- 适用场景：忘记配置台密码，无法登录（/admin/ 进不去）。
--
-- 为什么不能直接用 Oracle 函数算哈希？
--   网关的口令是 PBKDF2-HMAC-SHA256（12 万次迭代 + 随机盐），
--   Oracle 没有内置该算法，无法用一条 SQL 现场派生。
--   因此本脚本写入的是一组“预先算好”的固定值：
--       口令 = admin，盐 = spgw-admin-reset，迭代 = 120000
--
-- 安全提示：
--   * 盐是固定的，所以本文件泄露 = 任何人都能把账号重置成 admin；
--   * 重置后请立即登录并在「用户」里改密，改密后本脚本即失效；
--   * 若只是被锁定（连续 5 次输错），只跑最后一节清锁定即可，无需改密。
--
-- 执行：sqlplus <user>/<pwd> @db/reset-admin-password.sql
-- ============================================================

SET DEFINE OFF;
WHENEVER SQLERROR CONTINUE;

-- ---------- 1. 确认账号存在 ----------
SELECT USERNAME, ENABLED,
       TO_CHAR(LOCKED_UNTIL,'YYYY-MM-DD HH24:MI') AS LOCKED_UNTIL,
       FAIL_COUNT
  FROM SP_ADMIN_USER
 WHERE USERNAME = 'ADMIN';

-- ---------- 2. 重置口令为 admin ----------
UPDATE SP_ADMIN_USER
   SET PWD_HASH    = 'c8gId4a29jAR+wS34tB+bHnRdhdmyoFVhJq6AkhrTiI=',
       SALT        = 'c3Bndy1hZG1pbi1yZXNldA==',
       HASH_ALGO   = 'PBKDF2WithHmacSHA256',
       ITERATIONS  = 120000,
       FAIL_COUNT  = 0,
       LOCKED_UNTIL = NULL,
       UPDATED_AT  = SYSDATE
 WHERE USERNAME = 'ADMIN';

COMMIT;

-- ---------- 3. 校验 ----------
SELECT USERNAME, ENABLED, FAIL_COUNT, ITERATIONS,
       TO_CHAR(UPDATED_AT,'YYYY-MM-DD HH24:MI:SS') AS UPDATED_AT
  FROM SP_ADMIN_USER
 WHERE USERNAME = 'ADMIN';

-- 期望：ENABLED=Y、FAIL_COUNT=0、ITERATIONS=120000
-- 然后访问 /admin/ 用 admin / admin 登录，立即改密。

-- ---------- 4. 仅解锁（不改密码时用这一节） ----------
-- UPDATE SP_ADMIN_USER SET FAIL_COUNT = 0, LOCKED_UNTIL = NULL WHERE USERNAME = 'ADMIN';
-- COMMIT;
