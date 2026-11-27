package com.sp.gateway.support;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 请求参数 → JDBC 绑定类型的显式转换。
 *
 * 这些用例覆盖的是最容易在真实环境里变成 ORA-01722 / 错日期 的路径，
 * 不依赖 Oracle 连接，可在 CI 中直接运行。
 */
class ParamTypeConverterTest {

    @Test
    void numericStringsBecomeBigDecimal() {
        assertEquals(new BigDecimal("12345"), ParamTypeConverter.convert("12345", "NUMBER"));
        assertEquals(new BigDecimal("1234.5"), ParamTypeConverter.convert("1,234.5", "NUMBER"));
        assertEquals(new BigDecimal("7"), ParamTypeConverter.convert(7, "NUMBER"));
        assertEquals(new BigDecimal("9.5"), ParamTypeConverter.convert(new BigDecimal("9.5"), "NUMBER"));
    }

    @Test
    void blankNumberBecomesNull() {
        assertNull(ParamTypeConverter.convert("   ", "NUMBER"));
    }

    @Test
    void invalidNumberFailsWithActionableMessage() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ParamTypeConverter.convert("abc", "NUMBER"));
        assertTrue(ex.getMessage().contains("ORA-01722"));
    }

    @Test
    void stringsStayStrings() {
        assertEquals("123", ParamTypeConverter.convert(123, "VARCHAR2"));
        assertEquals("abc", ParamTypeConverter.convert("abc", "CHAR"));
    }

    @Test
    void dateStringsUseStrictParsing() {
        Timestamp t = (Timestamp) ParamTypeConverter.convert("2026-11-27", "DATE");
        assertEquals("2026-11-27 00:00:00.0", t.toString());

        Timestamp withTime = (Timestamp) ParamTypeConverter.convert("2026-11-27 12:34:56", "DATE");
        assertEquals("2026-11-27 12:34:56.0", withTime.toString());
    }

    @Test
    void compactDateIsNotMistakenForEpochMillis() {
        // 20261127 若按 epoch 毫秒解释会得到 1970-01-01，属于静默错值
        Timestamp t = (Timestamp) ParamTypeConverter.convert("20261127", "DATE");
        assertEquals("2026-11-27 00:00:00.0", t.toString());
    }

    @Test
    void epochSecondsAndMillisAreDistinguished() {
        Timestamp seconds = (Timestamp) ParamTypeConverter.convert("1750000000", "TIMESTAMP");
        assertEquals(1750000000000L, seconds.getTime());

        Timestamp millis = (Timestamp) ParamTypeConverter.convert("1750000000000", "TIMESTAMP");
        assertEquals(1750000000000L, millis.getTime());
    }

    @Test
    void invalidDateFails() {
        assertThrows(IllegalArgumentException.class,
                () -> ParamTypeConverter.convert("2026-13-40", "DATE"));
    }

    @Test
    void cursorValuesArePassedThrough() {
        assertEquals("x", ParamTypeConverter.convert("x", "CURSOR"));
        assertEquals("x", ParamTypeConverter.convert("x", "SYS_REFCURSOR"));
    }

    @Test
    void nullStaysNull() {
        assertNull(ParamTypeConverter.convert(null, "NUMBER"));
    }
}