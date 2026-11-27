package com.sp.gateway.support;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 返回结果的 OUT 参数键名规则。
 *
 * 与游标列名保持一致：P_RESULT -> pResult。
 */
class ResultKeyNamingTest {

    @Test
    void cursorParamKeysBecomeLowerCamel() {
        assertEquals("pResult", CamelCaseColumnMapRowMapper.toLowerCamel("P_RESULT"));
        assertEquals("pTotal", CamelCaseColumnMapRowMapper.toLowerCamel("P_TOTAL"));
        assertEquals("pDiscount", CamelCaseColumnMapRowMapper.toLowerCamel("P_DISCOUNT"));
        assertEquals("pOutResult", CamelCaseColumnMapRowMapper.toLowerCamel("P_OUT_RESULT"));
    }

    @Test
    void alreadyCamelParamKeysStayUnchanged() {
        assertEquals("pResult", CamelCaseColumnMapRowMapper.toLowerCamel("pResult"));
        assertEquals("result", CamelCaseColumnMapRowMapper.toLowerCamel("RESULT"));
        assertEquals("pResult1", CamelCaseColumnMapRowMapper.toLowerCamel("P_RESULT_1"));
    }
}
