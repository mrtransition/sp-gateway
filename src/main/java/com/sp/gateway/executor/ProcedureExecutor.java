package com.sp.gateway.executor;

import com.sp.gateway.cache.CallInstanceCache;
import com.sp.gateway.cache.ExecutionPlanCache;
import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.exception.SpExecutionException;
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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import static com.sp.gateway.support.CamelCaseColumnMapRowMapper.toLowerCamel;

/**
 * 存储过程唯一对外执行入口。
 *
 * 流程：取缓存的 SimpleJdbcCall → 校验入参 → 按事务模式决定是否包事务 → 执行 → 整理结果。
 */
@Component
public class ProcedureExecutor {

    private static final Logger log = LoggerFactory.getLogger(ProcedureExecutor.class);

    private final ExecutionPlanCache planCache;
    private final CallInstanceCache callCache;
    private final TransactionTemplate transactionTemplate;
    private final SpGatewayProperties properties;

    public ProcedureExecutor(ExecutionPlanCache planCache,
                             CallInstanceCache callCache,
                             TransactionTemplate transactionTemplate,
                             SpGatewayProperties properties) {
        this.planCache = planCache;
        this.callCache = callCache;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
    }

    /**
     * 执行存储过程。
     *
     * @param clientCode 调用方编码，为空时按公共配置（CLIENT_CODE='*'）解析
     * @param methodName 逻辑方法名
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> execute(String clientCode, String methodName, Map<String, Object> params) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        ExecutionPlan plan = planCache.get(key.getClientCode(), key.getMethodName());

        // 校验入参：DECLARED 模式下 REQUIRED=Y 的 IN 参数必须存在
        final Map<String, Object> finalParams = (params == null) ? Collections.emptyMap() : params;
        validateParams(plan, finalParams);

        // 按配置的 SQL_TYPE 显式转换 IN/INOUT 参数类型，
        // 避免数字参数以 String 绑定触发 ORA-01722 隐式转换失败
        final Map<String, Object> convertedParams = convertParams(plan, finalParams);

        try {
            // 用实际命中的配置行构建/复用实例：回退到公共配置时与"直接以 * 调用"共享同一实例
            SimpleJdbcCall call = callCache.getOrBuild(
                    plan.getResolvedClientCode(), key.getMethodName(), plan);
            MapSqlParameterSource source = new MapSqlParameterSource(convertedParams);

            if (plan.getTransactionMode() == TransactionMode.SPRING) {
                return transactionTemplate.execute(status -> doExecute(call, plan, source, convertedParams));
            } else {
                return doExecute(call, plan, source, convertedParams);
            }
        } catch (SpExecutionException e) {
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
                                          MapSqlParameterSource source, Map<String, Object> params) {
        try {
            Map<String, Object> raw = call.execute(source);
            return organizeResult(plan, raw);
        } catch (Exception e) {
            throw new SpExecutionException(plan.getClientCode(), plan.getMethodName(),
                    plan.getSchemaName(), plan.getPackageName(),
                    plan.getProcedureName(), e.getMessage(), e);
        }
    }

    private Map<String, Object> organizeResult(ExecutionPlan plan, Map<String, Object> raw) {
        // 返回给调用方的键名与游标列名保持同一风格（小驼峰）：
        //   P_RESULT -> pResult, P_TOTAL -> pTotal
        // 设为 original 可保留配置中的原始参数名。
        boolean camel = properties.resolveResultKeyStyle() == ResultKeyStyle.CAMEL;

        switch (plan.getResultMode()) {
            case CURSOR:
                Map<String, Object> cursors = new LinkedHashMap<>();
                for (ParamDefinition p : plan.getParams()) {
                    if (p.getDirection() == Direction.OUT
                            && SqlTypeMapper.isCursorType(p.getSqlType())) {
                        Object v = matchValue(raw, p.getName());
                        if (v != null) {
                            cursors.put(camel ? toLowerCamel(p.getName()) : p.getName(), v);
                        }
                    }
                }
                return cursors;
            case OUT_PARAMS:
                Map<String, Object> outs = new LinkedHashMap<>();
                for (ParamDefinition p : plan.getParams()) {
                    if (p.getDirection() != Direction.IN) {
                        Object v = matchValue(raw, p.getName());
                        if (v != null) {
                            outs.put(camel ? toLowerCamel(p.getName()) : p.getName(), v);
                        }
                    }
                }
                return outs;
            case NONE:
            default:
                return Collections.emptyMap();
        }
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
     * 按配置的 SQL_TYPE 转换 IN/INOUT 参数值。
     * 大小写不敏感匹配参数名，跳过 OUT/CURSOR 参数。
     */
    private Map<String, Object> convertParams(ExecutionPlan plan, Map<String, Object> params) {
        if (plan.getParams().isEmpty()) {
            return params;
        }
        Map<String, Object> converted = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            ParamDefinition def = findParamDef(plan, key);
            if (def != null && def.getDirection() != Direction.OUT) {
                try {
                    value = ParamTypeConverter.convert(value, def.getSqlType());
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(
                            "方法 [" + plan.getMethodName() + "] 参数 [" + key + "] " + e.getMessage());
                }
            }
            converted.put(key, value);
        }
        return converted;
    }

    /** 按名称（大小写不敏感）查找参数定义。 */
    private ParamDefinition findParamDef(ExecutionPlan plan, String name) {
        for (ParamDefinition p : plan.getParams()) {
            if (p.getName() != null && p.getName().equalsIgnoreCase(name)) {
                return p;
            }
        }
        return null;
    }

    private void validateParams(ExecutionPlan plan, Map<String, Object> params) {
        if (plan.getBindMode() == com.sp.gateway.plan.BindMode.DECLARED) {
            for (ParamDefinition p : plan.getParams()) {
                if (p.isRequired() && p.getDirection() == Direction.IN
                        && !containsKeyIgnoreCase(params, p.getName())) {
                    throw new IllegalArgumentException(
                            "Missing required IN parameter [" + p.getName() + "] for method [" +
                                    plan.getMethodName() + "]");
                }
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
