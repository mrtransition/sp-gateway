-- ============================================================
-- sp-gateway 迁移：配置台登录用户表
--
-- 用于给配置台（/admin/）加登录保护。新增一张独立表，
-- 不改动 SP_METHOD_CONFIG / SP_PARAM_DEF，对线上配置零影响。
--
-- 执行：sqlplus <user>/<pwd> @db/migrate-admin-user.sql
--
-- 说明：
--   * 密码只存 PBKDF2-HMAC-SHA256 派生值 + 随机盐，不可逆；
--   * 首次启动时应用会自动插入默认账号 ADMIN / admin（若表为空），
--     登录后请立即修改；
--   * 若应用账号没有建表权限，请由 DBA 执行本脚本。
-- ============================================================

SET DEFINE OFF;
WHENEVER SQLERROR CONTINUE;

-- ---------- 1. 用户表 ----------
CREATE TABLE SP_ADMIN_USER (
    ID               NUMBER         NOT NULL,
    USERNAME         VARCHAR2(64)   NOT NULL,
    DISPLAY_NAME     VARCHAR2(64),
    PWD_HASH         VARCHAR2(256)  NOT NULL,
    SALT             VARCHAR2(64)   NOT NULL,
    HASH_ALGO        VARCHAR2(40)   DEFAULT 'PBKDF2WithHmacSHA256' NOT NULL,
    ITERATIONS       NUMBER         DEFAULT 120000 NOT NULL,
    ENABLED          CHAR(1)        DEFAULT 'Y' NOT NULL,
    FAIL_COUNT       NUMBER         DEFAULT 0 NOT NULL,
    LOCKED_UNTIL     DATE,
    LAST_LOGIN_AT    DATE,
    CREATED_AT       DATE           DEFAULT SYSDATE NOT NULL,
    UPDATED_AT       DATE,
    CONSTRAINT PK_SP_ADMIN_USER PRIMARY KEY (ID),
    CONSTRAINT UK_SP_ADMIN_USER UNIQUE (USERNAME),
    CONSTRAINT CK_SP_ADMIN_USER_EN CHECK (ENABLED IN ('Y','N'))
);

-- ---------- 2. 主键序列 ----------
CREATE SEQUENCE SEQ_SP_ADMIN_USER START WITH 1 INCREMENT BY 1 NOCACHE NOCYCLE;

-- ---------- 3. 用户名大小写不敏感 ----------
CREATE UNIQUE INDEX UK_SP_ADMIN_USER_UPPER ON SP_ADMIN_USER (UPPER(USERNAME));

COMMIT;

-- ---------- 4. 校验 ----------
SELECT COLUMN_NAME, DATA_TYPE, NULLABLE
  FROM USER_TAB_COLUMNS
 WHERE TABLE_NAME = 'SP_ADMIN_USER'
 ORDER BY COLUMN_ID;

SELECT COUNT(*) AS USER_COUNT FROM SP_ADMIN_USER;

-- ---------- 5. 回滚（如需） ----------
-- DROP TABLE SP_ADMIN_USER CASCADE CONSTRAINTS;
-- DROP SEQUENCE SEQ_SP_ADMIN_USER;