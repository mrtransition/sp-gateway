package com.sp.gateway.api;

import com.sp.gateway.exception.GlobalExceptionHandler;
import com.sp.gateway.executor.ProcedureExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Collections;
import java.util.Map;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 执行入口的请求体解析与调用方头处理。
 *
 * 重点：{"params": null} 不能被当作“参数名为 params 的顶层对象”传给存储过程。
 */
class SpExecuteControllerTest {

    private ProcedureExecutor executor;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        executor = mock(ProcedureExecutor.class);
        mvc = MockMvcBuilders.standaloneSetup(new SpExecuteController(executor))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        when(executor.execute(anyString(), anyString(),
                org.mockito.ArgumentMatchers.<String, Object>anyMap()))
                .thenReturn(Collections.singletonMap("pResult", "ok"));
        // 清除 stubbing 产生的调用记录，避免影响后面的 verify 次数
        clearInvocations(executor);
    }

    @Test
    void wrappedParamsArePassedThrough() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{\"P_ID\":1}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is("OK")))
                .andExpect(jsonPath("$.method", is("syncOrder")))
                .andExpect(jsonPath("$.data.pResult", is("ok")));

        Map<String, Object> sent = captureParams();
        assertEquals(1, sent.get("P_ID"));
    }

    @Test
    void topLevelBodyIsTreatedAsParams() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"P_ID\":2}"))
                .andExpect(status().isOk());

        assertEquals(2, captureParams().get("P_ID"));
    }

    @Test
    void nullParamsMeansNoParameters() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":null}"))
                .andExpect(status().isOk());

        verify(executor).execute(eq("*"), eq("syncOrder"), eq(Collections.emptyMap()));
    }

    @Test
    void missingBodyMeansNoParameters() throws Exception {
        mvc.perform(post("/api/execute/syncOrder"))
                .andExpect(status().isOk());

        verify(executor).execute(eq("*"), eq("syncOrder"), eq(Collections.emptyMap()));
    }

    @Test
    void nonMapParamsValueStaysAsTopLevelParam() throws Exception {
        // 兼容参数名恰好叫 params 的过程，避免误判成包装对象
        mvc.perform(post("/api/execute/syncOrder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":\"x\"}"))
                .andExpect(status().isOk());

        assertEquals("x", captureParams().get("params"));
    }

    @Test
    void clientHeaderIsNormalizedAndEchoed() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "app_a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.client", is("APP_A")));

        verify(executor).execute(eq("APP_A"), eq("syncOrder"),
                org.mockito.ArgumentMatchers.<String, Object>anyMap());
    }

    @Test
    void percentEncodedChineseClientHeaderIsDecoded() throws Exception {
        // 中文不能直接放进 HTTP 头（Node 会抛 ERR_INVALID_CHAR），需用 UTF-8 百分号编码
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER,
                                "%E5%85%AC%E4%BC%97%E5%8F%B7")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{\"P_PATIENT_ID\":\"01060110386\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.client", is("公众号")));

        verify(executor).execute(eq("公众号"), eq("syncOrder"),
                org.mockito.ArgumentMatchers.<String, Object>anyMap());
    }

    @Test
    void malformedPercentEncodingReturnsBadRequest() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "%ZZ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("BAD_REQUEST")));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureParams() {
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(executor).execute(eq("*"), eq("syncOrder"), captor.capture());
        return captor.getValue();
    }
}