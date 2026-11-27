-- Fix for ORA-01722 in SPGW.PKG_ORDER.SYNC_ORDER
--
-- Root cause:
--   COMM.DEPT_DICT.DEPT_CODE is VARCHAR2(8) and contains non-numeric values
--   (e.g. 'N1030'). The procedure compared it with the NUMBER parameter
--   P_ORDER_ID:
--       WHERE t.dept_code = P_ORDER_ID
--   Oracle therefore converted DEPT_CODE to NUMBER for every row, which
--   raises ORA-01722 as soon as a non-numeric code is scanned.
--
--   The failure happens while the caller fetches the REF CURSOR, after the
--   PL/SQL block has finished, so the procedure's WHEN OTHERS handler cannot
--   catch it.
--
-- Fix:
--   Compare on the string side: DEPT_CODE = TO_CHAR(P_ORDER_ID).
--   TO_CHAR is applied to the parameter, so an index on DEPT_CODE can still
--   be used.

CREATE OR REPLACE PACKAGE BODY SPGW.PKG_ORDER AS

  PROCEDURE SYNC_ORDER(P_ORDER_ID IN NUMBER,
                       P_STATUS   IN VARCHAR2,
                       P_RESULT   OUT SYS_REFCURSOR) IS
  BEGIN
    -- Keep the original snake_case column names here. The gateway converts
    -- them to lower camelCase (DEPT_CODE -> deptCode). Do not use unquoted
    -- camelCase aliases such as "AS deptName": Oracle folds them to
    -- DEPTNAME and the original word boundary cannot be recovered.
    OPEN P_RESULT FOR
      SELECT t.dept_name, t.dept_code
        FROM dept_dict t
       WHERE t.dept_code = TO_CHAR(P_ORDER_ID);
  EXCEPTION
    WHEN OTHERS THEN
      OPEN P_RESULT FOR
        SELECT -1 AS order_id,
               '' AS order_no,
               'ERROR' AS order_status,
               SYSDATE AS create_time,
               SYSDATE AS update_time
          FROM DUAL;
  END SYNC_ORDER;

END PKG_ORDER;
/

SHOW ERRORS
