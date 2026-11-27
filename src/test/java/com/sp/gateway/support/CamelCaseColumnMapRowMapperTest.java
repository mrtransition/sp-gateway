package com.sp.gateway.support;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CamelCaseColumnMapRowMapperTest {

    @Test
    void convertsSnakeCaseToLowerCamel() {
        assertEquals("deptCode", CamelCaseColumnMapRowMapper.toLowerCamel("DEPT_CODE"));
        assertEquals("deptCode", CamelCaseColumnMapRowMapper.toLowerCamel("dept_code"));
        assertEquals("orderId", CamelCaseColumnMapRowMapper.toLowerCamel("ORDER_ID"));
        assertEquals("id", CamelCaseColumnMapRowMapper.toLowerCamel("ID"));
        assertEquals("deptName", CamelCaseColumnMapRowMapper.toLowerCamel("DEPT_NAME"));
    }

    @Test
    void handlesRepeatedAndEdgeUnderscores() {
        assertEquals("deptCode", CamelCaseColumnMapRowMapper.toLowerCamel("DEPT__CODE"));
        assertEquals("deptCode", CamelCaseColumnMapRowMapper.toLowerCamel("_DEPT_CODE_"));
        assertEquals("dept1Code", CamelCaseColumnMapRowMapper.toLowerCamel("DEPT_1_CODE"));
    }

    @Test
    void keepsExistingCamelCaseAndLowercasesAllUpper() {
        assertEquals("deptCode", CamelCaseColumnMapRowMapper.toLowerCamel("deptCode"));
        assertEquals("deptcode", CamelCaseColumnMapRowMapper.toLowerCamel("DEPTCODE"));
    }

    @Test
    void handlesNullAndEmpty() {
        assertNull(CamelCaseColumnMapRowMapper.toLowerCamel(null));
        assertEquals("", CamelCaseColumnMapRowMapper.toLowerCamel(""));
    }
}
