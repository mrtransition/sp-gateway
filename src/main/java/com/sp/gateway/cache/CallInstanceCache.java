package com.sp.gateway.cache;

import com.sp.gateway.plan.BindMode;
import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.plan.Direction;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ParamDefinition;
import com.sp.gateway.support.CamelCaseColumnMapRowMapper;
import com.sp.gateway.support.SqlTypeMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlInOutParameter;
import org.springframework.jdbc.core.SqlOutParameter;
import org.springframework.jdbc.core.SqlParameter;
import org.springframework.jdbc.core.simple.SimpleJdbcCall;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SimpleJdbcCall 实例缓存。
 *
 * 关键原则（设计文档 §1）：SimpleJdbcCall 是“一次性编译”对象，
 * 一个实例只对应一个存储过程，线程安全、可复用。
 * 缓存键为 methodName，值为构建好的 SimpleJdbcCall，
 * 避免每次调用都走一遍元数据解析和参数声明。
 */
@Component
public class CallInstanceCache {

    private static final Logger log = LoggerFactory.getLogger(CallInstanceCache.class);

    private final JdbcTemplate procedureJdbcTemplate;
    private final ConcurrentHashMap<String, SimpleJdbcCall> callCache = new ConcurrentHashMap<>();

    public CallInstanceCache(@Qualifier("procedureJdbcTemplate") JdbcTemplate procedureJdbcTemplate) {
        this.procedureJdbcTemplate = procedureJdbcTemplate;
    }

    /**
     * 取（或构建）SimpleJdbcCall 实例。
     * 缓存键为 (CLIENT_CODE, METHOD_NAME) 复合键：同一方法名为不同调用方
     * 配置了不同过程/参数时，必须得到各自独立的实例。
     */
    public SimpleJdbcCall getOrBuild(String clientCode, String methodName, ExecutionPlan plan) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        return callCache.computeIfAbsent(key.asCacheKey(), k -> buildCall(plan));
    }

    /** 兼容旧调用。 */
    public SimpleJdbcCall getOrBuild(String methodName, ExecutionPlan plan) {
        return getOrBuild(ConfigKey.DEFAULT_CLIENT, methodName, plan);
    }

    private SimpleJdbcCall buildCall(ExecutionPlan plan) {
        SimpleJdbcCall call = new SimpleJdbcCall(procedureJdbcTemplate)
                .withProcedureName(plan.getProcedureName());

        if (StringUtils.hasText(plan.getPackageName())) {
            call.withCatalogName(plan.getPackageName());
        }
        if (StringUtils.hasText(plan.getSchemaName())) {
            call.withSchemaName(plan.getSchemaName());
        }

        if (plan.getBindMode() == BindMode.METADATA) {
            // 路径 A：依赖元数据自动发现参数，仅为 OUT CURSOR 绑定 RowMapper
            for (ParamDefinition p : plan.getParams()) {
                if (p.getDirection() != Direction.IN && SqlTypeMapper.isCursorType(p.getSqlType())) {
                    call.returningResultSet(p.getName(), new CamelCaseColumnMapRowMapper());
                }
            }
        } else {
            // 路径 B：DECLARED —— 强制关闭元数据访问，显式声明全部参数
            call.withoutProcedureColumnMetaDataAccess();
            List<SqlParameter> declared = buildDeclaredParams(plan);
            call.declareParameters(declared.toArray(new SqlParameter[0]));
            // CURSOR OUT 仍单独绑定 returningResultSet，避免驱动版本间结果集键名不一致
            for (ParamDefinition p : plan.getParams()) {
                if (p.getDirection() == Direction.OUT &&
                        SqlTypeMapper.isCursorType(p.getSqlType())) {
                    call.returningResultSet(p.getName(), new CamelCaseColumnMapRowMapper());
                }
            }
        }

        call.compile();
        log.info("Built SimpleJdbcCall for method [{}], procedure [{}]",
                plan.getMethodName(),
                plan.getPackageName() != null ? plan.getPackageName() + "." + plan.getProcedureName()
                                              : plan.getProcedureName());
        return call;
    }

    private List<SqlParameter> buildDeclaredParams(ExecutionPlan plan) {
        List<SqlParameter> declared = new ArrayList<>();
        for (ParamDefinition p : plan.getParams()) {
            int sqlType = SqlTypeMapper.toJdbcType(p.getSqlType());
            switch (p.getDirection()) {
                case IN:
                    declared.add(new SqlParameter(p.getName(), sqlType));
                    break;
                case OUT:
                    declared.add(new SqlOutParameter(p.getName(), sqlType));
                    break;
                case INOUT:
                    declared.add(new SqlInOutParameter(p.getName(), sqlType));
                    break;
                default:
                    throw new IllegalStateException("Unknown direction: " + p.getDirection());
            }
        }
        return declared;
    }

    public void invalidate(String clientCode, String methodName) {
        callCache.remove(ConfigKey.of(clientCode, methodName).asCacheKey());
    }

    public void invalidate(String methodName) {
        invalidate(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    /** 清掉某方法名下的全部调用方实例（公共行变更时使用）。 */
    public void invalidateMethodAcrossClients(String methodName) {
        String suffix = '\u0000' + methodName.trim();
        callCache.keySet().removeIf(k -> k.endsWith(suffix));
    }

    public void invalidateAll() {
        callCache.clear();
    }

    public Map<String, SimpleJdbcCall> snapshot() {
        return new ConcurrentHashMap<>(callCache);
    }
}
