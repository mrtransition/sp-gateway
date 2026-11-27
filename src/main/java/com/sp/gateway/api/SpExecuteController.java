package com.sp.gateway.api;

import com.sp.gateway.executor.ProcedureExecutor;
import com.sp.gateway.plan.ConfigKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一执行入口：POST /api/execute/{methodName}
 * 请求体为 { "params": { ... } }，也可直接传参数对象。
 *
 * 多调用方：通过请求头 X-Client-Code 标识调用方。
 * - 传入时优先使用该调用方的专属配置，没有专属行则回退到公共配置（CLIENT_CODE='*'）；
 * - 不传时直接使用公共配置，与单调用方时代完全一致。
 * - 头值必须是 ASCII；中文等非 ASCII 编码请用 UTF-8 百分号编码（如 公众号 → %E5%85%AC%E4%BC%97%E5%8F%B7）。
 */
@RestController
@RequestMapping("/api/execute")
public class SpExecuteController {

    private static final Logger log = LoggerFactory.getLogger(SpExecuteController.class);

    /** 调用方编码请求头。 */
    public static final String CLIENT_HEADER = "X-Client-Code";

    private final ProcedureExecutor executor;

    public SpExecuteController(ProcedureExecutor executor) {
        this.executor = executor;
    }

    @PostMapping(value = "/{methodName}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> execute(@PathVariable String methodName,
                                       @RequestBody(required = false) Map<String, Object> body,
                                       @RequestHeader(value = CLIENT_HEADER, required = false) String clientCode) {
        long start = System.currentTimeMillis();
        Map<String, Object> params = extractParams(body);
        String client = ConfigKey.normalizeClient(decodeClientCode(clientCode));
        Map<String, Object> data = executor.execute(client, methodName, params);
        long cost = System.currentTimeMillis() - start;

        if (ConfigKey.DEFAULT_CLIENT.equals(client)) {
            log.info("Executed method [{}] in {} ms", methodName, cost);
        } else {
            log.info("Executed method [{}] for client [{}] in {} ms", methodName, client, cost);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", "OK");
        resp.put("method", methodName);
        // 仅在使用专属配置回显调用方，避免公共调用方多出一个无用字段
        if (!ConfigKey.DEFAULT_CLIENT.equals(client)) {
            resp.put("client", client);
        }
        resp.put("costMs", cost);
        resp.put("data", data);
        return resp;
    }

    /**
     * HTTP 头的值只能是 ASCII（Node/axios 会直接抛 ERR_INVALID_CHAR），
     * 因此非 ASCII 调用方编码允许用 UTF-8 百分号编码传输，这里解码后再匹配配置。
     * 只对包含 % 的值解码，避免把普通编码里的 + 误变成空格。
     */
    private String decodeClientCode(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        if (v.indexOf('%') < 0) {
            return v;
        }
        try {
            return URLDecoder.decode(v.replace("+", "%2B"), "UTF-8");
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "请求头 " + CLIENT_HEADER + " 的百分号编码不合法: " + v);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 不可用", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractParams(Map<String, Object> body) {
        if (body == null) {
            return Collections.emptyMap();
        }
        if (body.containsKey("params")) {
            Object params = body.get("params");
            // {"params": null} 视为“没有参数”，不能把整个 body 当作参数传下去，
            // 否则会给存储过程多绑一个名为 params 的未知参数。
            if (params == null) {
                return Collections.emptyMap();
            }
            if (params instanceof Map) {
                return (Map<String, Object>) params;
            }
            // 非 Map 的 params 值仍按“顶层直接传参”处理，兼容参数名恰好叫 params 的过程
        }
        // 允许直接把参数作为请求体顶层对象
        return body;
    }
}
