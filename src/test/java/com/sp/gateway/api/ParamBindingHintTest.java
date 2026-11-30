package com.sp.gateway.api;

import com.sp.gateway.exception.GlobalExceptionHandler;
import com.sp.gateway.exception.ParamBindingException;
import com.sp.gateway.executor.ProcedureExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Collections;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 参数不匹配时的响应应带"刷新缓存"提示。
 *
 * 背景：手工 UPDATE SP_PARAM_DEF 后未刷新缓存，网关仍持旧执行计划，
 * 表现为"库里配了 patientId，调用却报缺 P_PATIENT_ID"。
 * 这类问题单看报错很难联想到缓存，因此在响应里加 hint 指路。
 *
 * 同时要保证：提示只加在参数绑定类错误上，不影响其它 400。
 */
class ParamBindingHintTest {

    private static MockMvc mvc(ProcedureExecutor executor) {
        return MockMvcBuilders.standaloneSetup(new SpExecuteController(executor))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void missingParamResponseCarriesRefreshHint() throws Exception {
        ProcedureExecutor executor = mock(ProcedureExecutor.class);
        when(executor.execute(anyString(), anyString(), anyMap()))
                .thenThrow(new ParamBindingException(
                        "Missing required IN parameter [patientId] for method [getById]"));

        mvc(executor).perform(post("/api/execute/getById")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("BAD_REQUEST")))
                // 报错必须提示对外名，而不是过程参数名
                .andExpect(jsonPath("$.message", containsString("patientId")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.not(containsString("P_PATIENT_ID"))))
                .andExpect(jsonPath("$.hint", containsString("sp-refresh")))
                .andExpect(jsonPath("$.hint", containsString("SP_PARAM_DEF")));
    }

    @Test
    void hintIsNotAttachedToPlainBadRequest() throws Exception {
        // 百分号编码错误等普通 400 不应带"刷新缓存"提示，否则是误导
        ProcedureExecutor executor = mock(ProcedureExecutor.class);
        when(executor.execute(anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalArgumentException("请求头 X-Client-Code 的百分号编码不合法: %ZZ"));

        mvc(executor).perform(post("/api/execute/getById")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("BAD_REQUEST")))
                // hint 为 null：响应里不出现该字段的实质内容
                .andExpect(jsonPath("$.hint").doesNotExist());
    }

    @Test
    void hintTextMentionsBothRefreshForms() {
        assertTrue(ParamBindingException.HINT.contains("sp-refresh"));
        assertTrue(ParamBindingException.HINT.contains("/{methodName}"),
                "应说明可按方法刷新：" + ParamBindingException.HINT);
        assertFalse(ParamBindingException.HINT.contains("password"),
                "提示文本不得包含任何凭据相关内容");
    }

    @Test
    void successfulCallHasNoHint() throws Exception {
        ProcedureExecutor executor = mock(ProcedureExecutor.class);
        when(executor.execute(anyString(), anyString(), anyMap()))
                .thenReturn(Collections.<String, Object>singletonMap("rows", Collections.emptyList()));

        mvc(executor).perform(post("/api/execute/getById")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{\"patientId\":\"1\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is("OK")))
                .andExpect(jsonPath("$.hint").doesNotExist());
    }
}