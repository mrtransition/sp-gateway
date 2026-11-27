package com.sp.gateway.support;

import oracle.jdbc.OracleTypes;

import java.sql.Types;
import java.util.Locale;

/**
 * SQL 类型名 → JDBC 类型常量映射器。
 * CURSOR 统一映射为 OracleTypes.CURSOR。
 */
public final class SqlTypeMapper {

    private SqlTypeMapper() {}

    /**
     * 判断是否为游标类型。
     *
     * Oracle 字典与人工配置里 REF CURSOR 有 SYS_REFCURSOR / REF CURSOR / REF_CURSOR 等多种写法，
     * 运行时、缓存构建与配置校验必须使用同一套判定，否则会出现
     * “配置校验说没有游标、执行时又当游标处理”的不一致。
     */
    public static boolean isCursorType(String sqlTypeName) {
        if (sqlTypeName == null) {
            return false;
        }
        String t = sqlTypeName.trim().toUpperCase(Locale.ROOT);
        return "CURSOR".equals(t)
                || "SYS_REFCURSOR".equals(t)
                || "REF CURSOR".equals(t)
                || "REF_CURSOR".equals(t);
    }

    public static int toJdbcType(String sqlTypeName) {
        if (sqlTypeName == null) {
            throw new IllegalArgumentException("sqlType must not be null");
        }
        String t = sqlTypeName.trim().toUpperCase(Locale.ROOT);

        switch (t) {
            case "CURSOR":
            case "SYS_REFCURSOR":
            case "REF CURSOR":
            case "REF_CURSOR":
                return OracleTypes.CURSOR;
            case "VARCHAR":
            case "VARCHAR2":
                return Types.VARCHAR;
            case "CHAR":
                return Types.CHAR;
            case "NUMBER":
                return Types.NUMERIC;
            case "INTEGER":
            case "INT":
                return Types.INTEGER;
            case "BIGINT":
                return Types.BIGINT;
            case "FLOAT":
                return Types.FLOAT;
            case "DOUBLE":
            case "BINARY_DOUBLE":
                return Types.DOUBLE;
            case "DATE":
                return Types.DATE;
            case "TIMESTAMP":
                return Types.TIMESTAMP;
            case "CLOB":
                return Types.CLOB;
            case "BLOB":
                return Types.BLOB;
            case "BOOLEAN":
                return Types.BOOLEAN;
            default:
                // 兜底：尝试按 Types 常量名解析
                try {
                    return Types.class.getField(t).getInt(null);
                } catch (Exception ignore) {
                    // 未知类型回退为 VARCHAR，避免构建失败
                    return Types.VARCHAR;
                }
        }
    }
}
