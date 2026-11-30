package com.sp.gateway.api;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.exception.GlobalExceptionHandler;
import com.sp.gateway.executor.ProcedureExecutor;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.security.ClientAuthorizer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P1-2 端到端：伪造 X-Client-Code 的请求必须在进入 ProcedureExecutor 之前被拒绝。
 *
 * 断言重点是"未授权请求根本没有触发存储过程执行"，而不只是返回码。
 */
class SpExecuteControllerAuthTest {

    private ProcedureExecutor executor;
    private SimpleMeterRegistry registry;
    private SpGatewayProperties props;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        executor = mock(ProcedureExecutor.class);
        registry = new SimpleMeterRegistry();
        props = new SpGatewayProperties();
        props.setClientAuthMode("secret");
        props.setClientWhitelist(Arrays.asList("APP_A"));
        Map<String, String> secrets = new LinkedHashMap<>();
        secrets.put("APP_A", "s3cr3t");
        props.setClientSecrets(secrets);
        props.setClientSecretHeader("X-Client-Secret");

        ClientAuthorizer authorizer = new ClientAuthorizer(props, new GatewayMetrics(registry));
        mvc = MockMvcBuilders.standaloneSetup(
                        new SpExecuteController(executor, authorizer, props))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        when(executor.execute(anyString(), anyString(), anyMap()))
                .thenReturn(Collections.singletonMap("pResult", "ok"));
        clearInvocations(executor);
    }

    @Test
    void forgedClientCodeIsRejectedBeforeExecution() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "FAKE_CLIENT")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is("CLIENT_NOT_AUTHORIZED")))
                .andExpect(jsonPath("$.reason", is("unknown_client")));

        // 关键断言：越权请求绝不能触达存储过程
        verify(executor, never()).execute(anyString(), anyString(), anyMap());
    }

    @Test
    void missingSecretIsRejected() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "APP_A")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason", is("secret_missing")));

        verify(executor, never()).execute(anyString(), anyString(), anyMap());
    }

    @Test
    void wrongSecretIsRejected() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "APP_A")
                        .header("X-Client-Secret", "wrong")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason", is("secret_mismatch")));

        verify(executor, never()).execute(anyString(), anyString(), anyMap());
    }

    @Test
    void validClientAndSecretIsAllowed() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "app_a")
                        .header("X-Client-Secret", "s3cr3t")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is("OK")));

        verify(executor).execute(anyString(), anyString(), anyMap());
    }

    @Test
    void publicClientIsAllowedInSecretModeOnlyWithSecret() throws Exception {
        // 公共配置 '*' 不指向调用方专属过程，但 secret 模式下仍需密钥
        mvc.perform(post("/api/execute/syncOrder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.reason", is("secret_not_configured")));
    }

    @Test
    void offModeKeepsOriginalBehavior() throws Exception {
        props.setClientAuthMode("off");
        ClientAuthorizer authorizer = new ClientAuthorizer(props, new GatewayMetrics(registry));
        MockMvc openMvc = MockMvcBuilders.standaloneSetup(
                        new SpExecuteController(executor, authorizer, props))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        openMvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "ANY_CLIENT")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is("OK")));

        verify(executor).execute(anyString(), anyString(), anyMap());
    }

    @Test
    void rejectionIsCountedInMetrics() throws Exception {
        mvc.perform(post("/api/execute/syncOrder")
                        .header(SpExecuteController.CLIENT_HEADER, "FAKE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"params\":{}}"))
                .andExpect(status().isUnauthorized());

        double count = registry.counter(GatewayMetrics.CLIENT_AUTH_REJECTS,
                "client", "FAKE", "reason", "unknown_client").count();
        assertEquals(1.0, count, "拒绝必须计入审计指标");
    }
}
