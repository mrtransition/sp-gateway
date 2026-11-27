package com.sp.gateway.support;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 请求参数值 → JDBC 绑定类型的显式转换器。
 *
 * 背景：调用方传入的参数经 JSON 反序列化后类型不可靠（数字可能变成 String），
 * 若直接用 setString() 绑定到 NUMBER 参数，Oracle 驱动的隐式转换会依赖会话 NLS
 * 设置，在中文/特定格式环境下极易抛 ORA-01722 无效数字。
 *
 * 因此在绑定前，按 SP_PARAM_DEF.SQL_TYPE 将 IN 参数强制转成正确的 Java 类型，
 * 用 setBigDecimal/setInt/setTimestamp 等强类型绑定，绕开隐式转换。
 */
public final class ParamTypeConverter {

    private ParamTypeConverter() {}

    /**
     * 按目标 SQL 类型转换参数值。
     *
     * @param value    调用方传入的原始值
     * @param sqlType  SP_PARAM_DEF 中配置的 SQL 类型名（如 NUMBER、VARCHAR、DATE、CURSOR）
     * @return 转换后的值；OUT/CURSOR 参数原样返回（无需绑定输入值）
     */
    public static Object convert(Object value, String sqlType) {
        if (value == null) {
            return null;
        }
        if (sqlType == null) {
            return value;
        }

        // 游标是 OUT 参数，不转换输入值（统一按 SqlTypeMapper 的别名规则判定）
        if (SqlTypeMapper.isCursorType(sqlType)) {
            return value;
        }

        String t = sqlType.trim().toUpperCase(Locale.ROOT);

        switch (t) {
            case "NUMBER":
            case "INTEGER":
            case "INT":
            case "BIGINT":
            case "FLOAT":
            case "DOUBLE":
            case "BINARY_DOUBLE":
                return toNumber(value);

            case "VARCHAR":
            case "VARCHAR2":
            case "CHAR":
                return value.toString();

            case "DATE":
            case "TIMESTAMP":
                return toDate(value);

            case "CLOB":
            case "BLOB":
            case "BOOLEAN":
            default:
                // 未知/其他类型：保持原值，交由驱动处理
                return value;
        }
    }

    /** 转成数值类型，优先保留整数语义（避免 12345 变 12345.0）。 */
    private static Object toNumber(Object value) {
        if (value instanceof Number) {
            // 已是数字类型，统一规范为 BigDecimal（JDBC 对 NUMBER 最稳妥）
            if (value instanceof BigDecimal) {
                return value;
            }
            return new BigDecimal(value.toString());
        }
        String s = value.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        // 去除可能的前导符号与千分位空格
        s = s.replace(",", "").replace(" ", "");
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "无法将参数值 [" + value + "] 转换为数值类型 (ORA-01722 常见原因)");
        }
    }

    /** 转成时间类型，支持 java.util.Date、时间戳毫秒值、以及常见字符串格式。 */
    private static Object toDate(Object value) {
        if (value instanceof Timestamp) {
            return value;
        }
        if (value instanceof Date) {
            return new Timestamp(((Date) value).getTime());
        }
        if (value instanceof Number) {
            // 视为 epoch 毫秒
            return new Timestamp(((Number) value).longValue());
        }
        String s = value.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        // 纯数字：按位数区分 epoch 秒 / epoch 毫秒，8 位优先按 yyyyMMdd 解析。
        // 直接把 10 位秒级时间戳当成毫秒会得到 1970 年，属于静默错值，必须区分。
        if (s.matches("-?\\d+")) {
            String digits = s.startsWith("-") ? s.substring(1) : s;
            if (digits.length() == 8) {
                Timestamp compact = tryParse("yyyyMMdd", s);
                if (compact != null) {
                    return compact;
                }
            } else if (digits.length() == 10) {
                return new Timestamp(Long.parseLong(s) * 1000L);
            } else if (digits.length() >= 13) {
                return new Timestamp(Long.parseLong(s));
            }
            // 其他位数（如 1~7 位、11~12 位）按 epoch 毫秒处理
            return new Timestamp(Long.parseLong(s));
        }
        // 常见字符串格式
        String[] patterns = {
                "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss",
                "yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd'T'HH:mm:ss.SSS",
                "yyyy/MM/dd HH:mm:ss", "yyyy-MM-dd", "yyyy/MM/dd", "yyyyMMdd"
        };
        for (String p : patterns) {
            Timestamp d = tryParse(p, s);
            if (d != null) {
                return d;
            }
        }
        throw new IllegalArgumentException(
                "无法将参数值 [" + value + "] 解析为日期时间，支持的格式: "
                        + String.join(", ", patterns) + " 或 epoch 秒/毫秒");
    }

    /** 严格按指定格式解析，失败返回 null，由调用方继续尝试其他格式。 */
    private static Timestamp tryParse(String pattern, String value) {
        try {
            SimpleDateFormat sdf = new SimpleDateFormat(pattern);
            sdf.setLenient(false);
            Date d = sdf.parse(value);
            return new Timestamp(d.getTime());
        } catch (ParseException ignore) {
            return null;
        }
    }
}
