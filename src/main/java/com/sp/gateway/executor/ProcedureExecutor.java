package com.sp.gateway.executor;

import com.sp.gateway.cache.CallInstanceCache;
import com.sp.gateway.cache.ExecutionPlanCache;
import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.exception.ParamBindingException;
import com.sp.gateway.exception.SpExecutionException;
import com.sp.gateway.exception.SpProcedureReportedException;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.plan.Direction;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ParamDefinition;
import com.sp.gateway.plan.ResultKeyStyle;
import com.sp.gateway.plan.ResultMode;
import com.sp.gateway.plan.TransactionMode;
import com.sp.gateway.support.CamelCaseColumnMapRowMapper;
import com.sp.gateway.support.ParamTypeConverter;
import com.sp.gateway.support.SqlTypeMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.SimpleJdbcCall;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import static com.sp.gateway.support.CamelCaseColumnMapRowMapper.toLowerCamel;

/**
 * 存储过程唯一对外执行入口。
 *
 * 流程：取缓存的 SimpleJdbcCall → 校验入参 → 按事务模式决定是否包事务 → 执行 → 整理结果。
 *
 * 语句级超时（P0-3）：按 (调用方, 方法) 解析 sp-gateway.query-timeout-seconds 或
 * sp-gateway.method-query-timeouts，命中后使用带 setQueryTimeout 的 JdbcTemplate 构建调用，
 * 慢过程不会长期占用执行线程与数据库连接。超时触发时记录 sp-gateway.execution.timeouts 指标。
 *
 * 错误可见性：Oracle 过程常用 O_ERR_CODE := SQLCODE 回报错误（WHEN OTHERS 吞掉异常），
 * 此时 JDBC 层不会抛异常。因此执行后必须检查回填的错误码，并让 CURSOR 模式同样返回
 * 非游标 OUT 参数，否则失败会被伪装成“成功但结果为空”。
 */
@Component
public class ProcedureExecutor {

    private static final Logger log = LoggerFactory.getLogger(ProcedureExecutor.class);

    /** Oracle 取消语句时抛出的 ORA 错误码。 */
    private static final int ORA_QUERY_TIMEOUT = 1013;

    private final ExecutionPlanCache planCache;
    private final CallInstanceCache callCache;
    private final TransactionTemplate transactionTemplate;
    private final SpGatewayProperties properties;
    private final GatewayMetrics metrics;

    public ProcedureExecutor(ExecutionPlanCache planCache,
                             CallInstanceCache callCache,
                             TransactionTemplate transactionTemplate,
                             SpGatewayProperties properties,
                             GatewayMetrics metrics) {
        this.planCache = planCache;
        this.callCache = callCache;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * 执行存储过程。
     *
     * @param clientCode 调用方编码，为空时按公共配置（CLIENT_CODE='*'）解析
     * @param methodName 逻辑方法名
     */
    public Map<String, Object> execute(String clientCode, String methodName, Map<String, Object> params) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        ExecutionPlan plan = planCache.get(key.getClientCode(), key.getMethodName());

        // 校验入参：DECLARED 模式下 REQUIRED=Y 的 IN 参数必须存在（按对外参数名判断）
        final Map<String, Object> finalParams = (params == null) ? Collections.emptyMap() : params;
        validateParams(plan, finalParams);

        // 入参翻译：对外参数名 → 存储过程参数名，并按 API_TYPE（缺省 SQL_TYPE）转换类型。
        // 这样调用方只面对 API 字段名，过程改名/换类型不会影响契约。
        final Map<String, Object> procedureParams = toProcedureParams(plan, finalParams);

        // 按方法解析语句级超时：请求调用方 → 实际命中行 → 全局默认
        final int timeoutSeconds = properties.resolveQueryTimeoutSeconds(
                key.getClientCode(), plan.getResolvedClientCode(), key.getMethodName());

        try {
            // 用实际命中的配置行构建/复用实例：回退到公共配置时与"直接以 * 调用"共享同一实例
            SimpleJdbcCall call = callCache.getOrBuild(
                    plan.getResolvedClientCode(), key.getMethodName(), plan, timeoutSeconds);
            MapSqlParameterSource source = new MapSqlParameterSource(procedureParams);

            if (plan.getTransactionMode() == TransactionMode.SPRING) {
                return transactionTemplate.execute(status -> doExecute(call, plan, source, timeoutSeconds));
            } else {
                return doExecute(call, plan, source, timeoutSeconds);
            }
        } catch (SpExecutionException e) {
            throw e;
        } catch (SpProcedureReportedException e) {
            throw e;
        } catch (Exception e) {
            throw new SpExecutionException(plan.getClientCode(), methodName,
                    plan.getSchemaName(), plan.getPackageName(),
                    plan.getProcedureName(), e.getMessage(), e);
        }
    }

    /** 兼容旧调用：按公共配置执行。 */
    public Map<String, Object> execute(String methodName, Map<String, Object> params) {
        return execute(ConfigKey.DEFAULT_CLIENT, methodName, params);
    }

    private Map<String, Object> doExecute(SimpleJdbcCall call, ExecutionPlan plan,
                                          MapSqlParameterSource source, int timeoutSeconds) {
        long start = System.nanoTime();
        try {
            Map<String, Object> raw = call.execute(source);
            // 过程中的 WHEN OTHERS 会吞掉异常并回填 O_ERR_CODE，JDBC 层看不出失败；
            // 必须显式检查，否则调用方只会收到空结果集。
            checkReportedError(plan, raw);
            return organizeResult(plan, raw);
        } catch (SpProcedureReportedException e) {
            // 已是带过程标识的明确失败，不能被下面的统一包装覆盖成 SpExecutionException
            throw e;
        } catch (Exception e) {
            if (isQueryTimeout(e, timeoutSeconds)) {
                metrics.recordExecutionTimeout(plan.getMethodName());
                log.warn("SP call timed out after {}s [client={}, method={}, procedure={}]",
                        timeoutSeconds, plan.getClientCode(), plan.getMethodName(),
                        plan.getPackageName() != null
                                ? plan.getPackageName() + "." + plan.getProcedureName()
                                : plan.getProcedureName());
            } else {
                log.debug("SP call failed after {} ms [method={}]: {}",
                        (System.nanoTime() - start) / 1_000_000L, plan.getMethodName(), e.getMessage());
            }
            throw new SpExecutionException(plan.getClientCode(), plan.getMethodName(),
                    plan.getSchemaName(), plan.getPackageName(),
                    plan.getProcedureName(), e.getMessage(), e);
        }
    }

    /**
     * 判定异常是否为语句级超时。
     *
     * Oracle 在 queryTimeout 到期时以 ORA-01013（用户请求取消当前操作）返回，
     * 部分驱动版本则以 SQLTimeoutException 抛出，两种都按超时处理。
     * 仅在本次调用确实设置了超时才归类，避免把人工 KILL SESSION 误算成超时。
     */
    private boolean isQueryTimeout(Throwable error, int timeoutSeconds) {
        if (timeoutSeconds <= 0) {
            return false;
        }
        Throwable t = error;
        while (t != null) {
            if (t instanceof java.sql.SQLTimeoutException) {
                return true;
            }
            if (t instanceof SQLException && ((SQLException) t).getErrorCode() == ORA_QUERY_TIMEOUT) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private Map<String, Object> organizeResult(ExecutionPlan plan, Map<String, Object> raw) {
        // 返回给调用方的键名与游标列名保持同一风格（小驼峰）：
        //   P_RESULT -> pResult, P_TOTAL -> pTotal
        // 设为 original 可保留配置中的原始参数名。
        boolean camel = properties.resolveResultKeyStyle() == ResultKeyStyle.CAMEL;

        switch (plan.getResultMode()) {
            case CURSOR:
                // CURSOR 模式同样必须返回非游标的 OUT 参数（O_ERR_CODE / O_ERR_MSG / O_TOTAL 等）：
                // 过程常把错误码放在 OUT 里而不是抛异常，只返回游标会把失败伪装成“空结果集”。
                Map<String, Object> result = new LinkedHashMap<>();
                for (ParamDefinition p : plan.getParams()) {
                    if (!p.isOutput()) {
                        continue;
                    }
                    // 取值用过程名（驱动返回的是过程参数名），输出键用对外名
                    Object v = matchValue(raw, p.getProcName());
                    if (v != null) {
                        result.put(apiKey(p, camel), v);
                    }
                }
                return result;
            case OUT_PARAMS:
                Map<String, Object> outs = new LinkedHashMap<>();
                for (ParamDefinition p : plan.getParams()) {
                    if (!p.isOutput()) {
                        continue;
                    }
                    Object v = matchValue(raw, p.getProcName());
                    if (v != null) {
                        outs.put(apiKey(p, camel), v);
                    }
                }
                return outs;
            case NONE:
            default:
                return Collections.emptyMap();
        }
    }

    /**
     * 计算 OUT 参数在响应中的键名。
     *
     * <p>若单独配置了 API 名，**按调用方给定的名字原样输出**——那是契约的一部分，
     * 不应再被 camel 风格二次改写（否则配置 {@code pResult} 会变成 {@code pResult}、
     * 配置 {@code totalCount} 会保持原样，但配置 {@code TOTAL} 会变成 {@code total}，难以预期）。
     * 未配置 API 名时沿用旧的 camel/original 规则，保证存量行为不变。
     */
    private String apiKey(ParamDefinition p, boolean camel) {
        if (p.hasDistinctApiName()) {
            return p.getApiName();
        }
        String procName = p.getProcName();
        return camel ? toLowerCamel(procName) : procName;
    }

    /**
     * 检查过程是否通过 OUT 参数回填了错误。
     *
     * Oracle 过程常见写法 {@code O_ERR_CODE := SQLCODE; O_ERR_MSG := SQLERRM;}，
     * 这类失败不会抛 JDBC 异常。若不检查，调用方只会看到空结果集。
     * 错误码参数按名称约定识别（ERR_CODE / ERRCODE / ERROR_CODE，大小写不敏感），
     * 成功码由 {@code sp-gateway.success-error-codes} 定义（默认 0 与 -1）。
     *
     * @throws SpProcedureReportedException 过程回填了非成功错误码
     */
    private void checkReportedError(ExecutionPlan plan, Map<String, Object> raw) {
        if (!properties.isDetectReportedError() || raw == null || raw.isEmpty()) {
            return;
        }
        Object codeValue = findErrorCodeValue(plan, raw);
        if (codeValue == null) {
            return;
        }
        String code = String.valueOf(codeValue).trim();
        if (properties.isReportedSuccess(code)) {
            return;
        }
        String message = findErrorMessageValue(plan, raw);
        log.warn("SP reported failure [client={}, method={}, procedure={}, code={}, message={}]",
                plan.getClientCode(), plan.getMethodName(),
                plan.getPackageName() != null
                        ? plan.getPackageName() + "." + plan.getProcedureName()
                        : plan.getProcedureName(),
                code, message);
        throw new SpProcedureReportedException(plan.getClientCode(), plan.getMethodName(),
                plan.getSchemaName(), plan.getPackageName(), plan.getProcedureName(), code, message);
    }

    /** 在配置参数中找错误码 OUT 参数，并从原始结果取值。 */
    private Object findErrorCodeValue(ExecutionPlan plan, Map<String, Object> raw) {
        for (ParamDefinition p : plan.getParams()) {
            // 识别基于过程名（过程侧约定 O_ERR_CODE），同时兼容按 API 名命名的情况
            if (p.isOutput() && (isErrorCodeName(p.getProcName()) || isErrorCodeName(p.getApiName()))) {
                Object v = matchValue(raw, p.getProcName());
                if (v != null) {
                    return v;
                }
            }
        }
        return null;
    }

    /** 在配置参数中找错误信息 OUT 参数，并从原始结果取值。 */
    private String findErrorMessageValue(ExecutionPlan plan, Map<String, Object> raw) {
        for (ParamDefinition p : plan.getParams()) {
            if (p.isOutput() && (isErrorMessageName(p.getProcName()) || isErrorMessageName(p.getApiName()))) {
                Object v = matchValue(raw, p.getProcName());
                if (v != null) {
                    String s = String.valueOf(v).trim();
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            }
        }
        // 错误码存在但没配错误信息参数时，至少把错误码带回去
        return null;
    }

    /** 错误码参数名判定：ERR_CODE / ERRCODE / ERROR_CODE / O_ERR_CODE / P_ERR_CODE 等。 */
    private boolean isErrorCodeName(String name) {
        if (name == null) {
            return false;
        }
        String n = name.trim().toUpperCase(java.util.Locale.ROOT).replace('_', ' ');
        n = n.replace(" ", "");
        return n.endsWith("ERRCODE") || n.endsWith("ERRORCODE");
    }

    /** 错误信息参数名判定：ERR_MSG / ERRMSG / ERROR_MSG / ERROR_MESSAGE 等。 */
    private boolean isErrorMessageName(String name) {
        if (name == null) {
            return false;
        }
        String n = name.trim().toUpperCase(java.util.Locale.ROOT).replace("_", "");
        return n.endsWith("ERRMSG") || n.endsWith("ERRMESSAGE")
                || n.endsWith("ERRORMSG") || n.endsWith("ERRORMESSAGE");
    }

    /** 大小写不敏感匹配结果键（兜底驱动返回键名大小写不一致）。 */
    private Object matchValue(Map<String, Object> raw, String key) {
        if (raw.containsKey(key)) {
            return raw.get(key);
        }
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * 入参翻译：把对外参数（API 名）映射为存储过程参数名，并按对外类型转换值。
     *
     * <p>规则：
     * <ol>
     *   <li>按 {@link ParamDefinition#getApiName()} 匹配请求键（大小写不敏感）；</li>
     *   <li>命中后以 {@link ParamDefinition#getProcName()} 作为绑定键——JDBC 只认过程名；</li>
     *   <li>类型转换优先用 API_TYPE，未配置则用 SQL_TYPE（对外类型可独立于过程类型）；</li>
     *   <li>请求里带但配置中不存在的键原样透传，保持旧行为（METADATA 模式允许直接传过程名）。</li>
     * </ol>
     * 未配置 API 名时 apiName == procName，行为与改造前完全一致。
     */
    private Map<String, Object> toProcedureParams(ExecutionPlan plan, Map<String, Object> params) {
        if (plan.getParams().isEmpty() || params.isEmpty()) {
            return params;
        }
        Map<String, Object> mapped = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            ParamDefinition def = findParamDefByApiName(plan, key);
            if (def == null) {
                // 未在配置中声明的键：保持原样（兼容按过程名直传的存量调用方）
                mapped.put(key, value);
                continue;
            }
            if (!def.isInput()) {
                // 纯 OUT 参数不应由调用方传入，忽略以避免把值绑到过程参数上
                continue;
            }
            try {
                value = ParamTypeConverter.convert(value, def.getApiType());
            } catch (IllegalArgumentException e) {
                // 类型不匹配同属"参数与计划不一致"，一并给出刷新提示
                throw new ParamBindingException(
                        "方法 [" + plan.getMethodName() + "] 参数 [" + key + "] " + e.getMessage(), e);
            }
            // 注意：绑定键必须用过程名，不能用 API 名
            mapped.put(def.getProcName(), value);
        }
        return mapped;
    }

    /** 按对外参数名查找定义（大小写不敏感）。 */
    private ParamDefinition findParamDefByApiName(ExecutionPlan plan, String apiName) {
        if (apiName == null) {
            return null;
        }
        for (ParamDefinition p : plan.getParams()) {
            if (apiName.equalsIgnoreCase(p.getApiName())) {
                return p;
            }
        }
        return null;
    }

    private void validateParams(ExecutionPlan plan, Map<String, Object> params) {
        // DECLARED 与 METADATA 都要做前置校验：
        // METADATA 模式虽然由驱动自动发现签名，但缺参数时 Spring 抛的是
        // "Required input parameter 'P_XXX' is missing"——会泄漏过程参数名。
        // 前置按对外名拦下，既提前报错，也保证错误信息只含 API 名。
        for (ParamDefinition p : plan.getParams()) {
            if (p.isRequired() && p.getDirection() == Direction.IN
                    && !containsKeyIgnoreCase(params, p.getApiName())) {
                throw new ParamBindingException(
                        "Missing required IN parameter [" + p.getApiName() + "] for method [" +
                                plan.getMethodName() + "]");
            }
        }
    }

    private boolean containsKeyIgnoreCase(Map<String, Object> map, String key) {
        if (map.containsKey(key)) return true;
        for (String k : map.keySet()) {
            if (k != null && k.equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    /**
     * 刷新单个方法：先清 SimpleJdbcCall，再清 ExecutionPlan（设计文档 §5.1）。
     *
     * 同时清理该方法的公共配置与所有调用方的专属配置 ——
     * 一次配置变更无法预判哪些调用方会回退到公共行，全清最安全，
     * 代价仅是下次调用重新解析一次配置。
     */
    public void invalidate(String methodName) {
        callCache.invalidateMethodAcrossClients(methodName);
        planCache.invalidateMethodAcrossClients(methodName);
    }

    /** 只失效指定调用方的配置。 */
    public void invalidate(String clientCode, String methodName) {
        callCache.invalidate(clientCode, methodName);
        planCache.invalidate(clientCode, methodName);
    }

    public void invalidateAll() {
        callCache.invalidateAll();
        planCache.invalidateAll();
    }
}
