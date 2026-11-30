-- ============================================================
-- sp-gateway 迁移：为 SP_PARAM_DEF 增加 API 侧参数名/类型
--
-- 背景：原实现 API 入参名必须与存储过程参数名完全一致，导致
--       1) 外部字段命名被数据库实现细节绑定，改过程名会破坏调用方；
--       2) 不同调用方无法对同一过程使用各自的字段名（参数隔离困难）；
--       3) 入参与出参只能沿用过程参数的原始风格。
--
-- 迁移后：
--   PARAM_NAME   存储过程真实参数名（JDBC 绑定用，不在 API 暴露）
--   API_NAME     对外参数名；NULL 表示与 PARAM_NAME 相同
--   API_TYPE     对外类型；NULL 表示与 SQL_TYPE 相同
--
-- 兼容性：新增列全部可空，存量数据无需回填——NULL 即“沿用原行为”，
--         迁移后网关行为与迁移前完全一致。
--
-- 执行：sqlplus <user>/<pwd> @db/migrate-param-api-name.sql
-- ============================================================

SET DEFINE OFF;
WHENEVER SQLERROR CONTINUE;

-- ---------- 1. 增加列（列已存在会报 ORA-01430，可忽略） ----------
ALTER TABLE SP_PARAM_DEF ADD (API_NAME VARCHAR2(100));

ALTER TABLE SP_PARAM_DEF ADD (API_TYPE VARCHAR2(50));

COMMIT;

-- ---------- 2. 校验 ----------
-- 期望：SP_PARAM_DEF 存在 API_NAME / API_TYPE 两列，且均为可空
SELECT COLUMN_NAME, DATA_TYPE, DATA_LENGTH, NULLABLE
  FROM USER_TAB_COLUMNS
 WHERE TABLE_NAME = 'SP_PARAM_DEF'
   AND COLUMN_NAME IN ('API_NAME', 'API_TYPE')
 ORDER BY COLUMN_NAME;

-- 期望：行数不变，且 API_NAME 全为空（沿用 PARAM_NAME）
SELECT COUNT(*) AS TOTAL,
       COUNT(API_NAME) AS WITH_API_NAME
  FROM SP_PARAM_DEF;

-- ---------- 3. 可选：为既有参数显式回填 API_NAME ----------
-- 不回填也能用（NULL 等价于同名）。若希望表里直接看到对外字段名，执行：
-- UPDATE SP_PARAM_DEF SET API_NAME = PARAM_NAME WHERE API_NAME IS NULL;
-- COMMIT;

-- ---------- 4. 回滚（如需） ----------
-- ALTER TABLE SP_PARAM_DEF DROP COLUMN API_TYPE;
-- ALTER TABLE SP_PARAM_DEF DROP COLUMN API_NAME;
