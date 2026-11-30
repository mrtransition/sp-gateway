package com.sp.gateway.plan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.sp.gateway.support.SqlTypeMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 从配置表查询并组装 ExecutionPlan，同时做静态校验。
 *
 * 多调用方解析顺序（设计：精确命中优先，缺省回退）：
 *   1. 按 (CLIENT_CODE, METHOD_NAME) 精确查询；
 *   2. 未命中则回退到 ('*', METHOD_NAME) 公共配置；
 *   3. 仍未命中则报错。
 *
 * 静态校验规则（详见设计文档 §3）：
 * 1. PACKAGE_NAME 为空时 SCHEMA_NAME 用于 withSchemaName，不按包处理；
 * 2. RESULT_MODE=CURSOR 时 params 中至少有一个 OUT 且 sqlType 为 CURSOR；
 * 3. BIND_MODE=DECLARED 时所有 REQUIRED=Y 的 IN 参数必须能在调用请求中找到同名键（执行期校验）。
 */
@Component
public class ExecutionPlanResolver {

    private static final Logger log = LoggerFactory.getLogger(ExecutionPlanResolver.class);

    private final JdbcTemplate jdbcTemplate;

    public ExecutionPlanResolver(@Qualifier("configJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final String SELECT_METHOD =
            "SELECT CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME, " +
            "       BIND_MODE, RESULT_MODE, TRANSACTION_MODE, ENABLED " +
            "FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?";

    // DECLARED 模式下 SimpleJdbcCall 按声明顺序生成 {call proc(?, ?, ...)}，
    // 因此必须按过程签名的位置排序；POSITION 为空时回退到 ID 顺序。
    private static final String SELECT_PARAMS =
            "SELECT PARAM_NAME, API_NAME, PARAM_DIRECTION, SQL_TYPE, API_TYPE, POSITION, REQUIRED " +
            "FROM SP_PARAM_DEF WHERE CLIENT_CODE = ? AND METHOD_NAME = ? " +
            "ORDER BY CASE WHEN POSITION IS NULL THEN 1 ELSE 0 END, POSITION, ID";

    /**
     * 解析执行计划。clientCode 为空时按公共配置处理。
     *
     * @throws ConfigResolutionException 精确与默认配置都不存在，或配置被停用
     */
    public ExecutionPlan resolve(String clientCode, String methodName) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        Map<String, Object> row = selectMethod(key);

        boolean fellBack = false;
        if (row == null && !key.isDefaultClient()) {
            // 回退：使用公共配置
            row = selectMethod(key.fallback());
            if (row != null) {
                fellBack = true;
                log.debug("Method [{}] for client [{}] falls back to default config",
                        key.getMethodName(), key.getClientCode());
            }
        }
        if (row == null) {
            throw new ConfigResolutionException(
                    "Method config not found for client [" + key.getClientCode() +
                            "] method [" + key.getMethodName() + "]");
        }

        // 停用判定：以实际命中的那一行为准（专属行停用不应影响其他调用方）
        String enabled = row.get("ENABLED") == null ? "Y" : row.get("ENABLED").toString();
        if (!"Y".equalsIgnoreCase(enabled)) {
            throw new ConfigResolutionException(
                    "Method not enabled: " + key.getMethodName() +
                            (fellBack ? " (default config)" : " (client " + key.getClientCode() + ")"));
        }

        String effectiveClient = asString(row.get("CLIENT_CODE"));
        if (effectiveClient == null) {
            effectiveClient = key.getClientCode();
        }

        String schemaName = asString(row.get("SCHEMA_NAME"));
        String packageName = asString(row.get("PACKAGE_NAME"));
        String procedureName = asString(row.get("PROCEDURE_NAME"));
        if (procedureName == null) {
            throw new IllegalStateException("PROCEDURE_NAME is empty for method [" + key + "]");
        }

        // 配置表枚举值异常属于服务端配置问题：给出明确字段与可选值，
        // 而不是让 valueOf 抛出的 NPE/IllegalArgumentException 变成含糊的 400。
        BindMode bindMode = parseEnum(BindMode.class, asString(row.get("BIND_MODE")),
                BindMode.METADATA, "BIND_MODE", key);
        ResultMode resultMode = parseEnum(ResultMode.class, asString(row.get("RESULT_MODE")),
                ResultMode.CURSOR, "RESULT_MODE", key);
        TransactionMode txMode = parseEnum(TransactionMode.class, asString(row.get("TRANSACTION_MODE")),
                TransactionMode.NONE, "TRANSACTION_MODE", key);

        List<ParamDefinition> params = loadParams(effectiveClient, key.getMethodName());

        // 静态校验 1: 包名为空时 schema 用于 withSchemaName，二者不冲突即可
        if ((packageName == null || packageName.isEmpty()) && (schemaName == null || schemaName.isEmpty())) {
            log.warn("Method [{}] has neither package nor schema, will use current connection user.",
                    key.getMethodName());
        }

        // 静态校验 2: DECLARED 必须声明全部参数，否则 SimpleJdbcCall 无法生成调用签名
        if (bindMode == BindMode.DECLARED && params.isEmpty()) {
            throw new IllegalStateException(
                    "BIND_MODE=DECLARED but no params defined for method: " + key);
        }

        // 静态校验 3: RESULT_MODE=CURSOR 必须有 OUT CURSOR 参数
        if (resultMode == ResultMode.CURSOR) {
            boolean hasCursor = false;
            for (ParamDefinition p : params) {
                if (p.getDirection() == Direction.OUT
                        && SqlTypeMapper.isCursorType(p.getSqlType())) {
                    hasCursor = true;
                    break;
                }
            }
            if (!hasCursor) {
                throw new IllegalStateException(
                        "RESULT_MODE=CURSOR but no OUT CURSOR param defined for method: " + key);
            }
        }

        return new ExecutionPlan(key.getClientCode(), effectiveClient, key.getMethodName(),
                schemaName, packageName, procedureName, bindMode, resultMode, txMode, params, fellBack);
    }

    /** 兼容旧调用：不带调用方时按公共配置解析。 */
    public ExecutionPlan resolve(String methodName) {
        return resolve(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    private Map<String, Object> selectMethod(ConfigKey key) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                SELECT_METHOD, key.getClientCode(), key.getMethodName());
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean exists(String clientCode, String methodName) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                Long.class, key.getClientCode(), key.getMethodName());
        return count != null && count > 0;
    }

    private List<ParamDefinition> loadParams(String clientCode, String methodName) {
        // 表不存在（未建配置表）时返回空列表，供 METADATA 模式使用；
        // 其他查询异常直接抛出，避免掩盖真实错误（如字符集不支持、权限不足）。
        try {
            return jdbcTemplate.query(SELECT_PARAMS, new Object[]{clientCode, methodName},
                    new RowMapper<ParamDefinition>() {
                @Override
                public ParamDefinition mapRow(ResultSet rs, int rowNum) throws SQLException {
                    String procName = rs.getString("PARAM_NAME");
                    String apiName = rs.getString("API_NAME");
                    Direction dir = Direction.valueOf(rs.getString("PARAM_DIRECTION").toUpperCase());
                    String sqlType = rs.getString("SQL_TYPE");
                    String apiType = rs.getString("API_TYPE");
                    int pos = rs.getInt("POSITION");
                    boolean required = "Y".equalsIgnoreCase(rs.getString("REQUIRED"));
                    Integer position = rs.wasNull() ? null : pos;
                    return new ParamDefinition(procName, apiName, dir, sqlType, apiType, position, required);
                }
            });
        } catch (org.springframework.jdbc.BadSqlGrammarException e) {
            log.warn("SP_PARAM_DEF table may not exist for [{}]: {}. Return empty list.",
                    methodName, e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 解析配置表中的枚举列；为空时使用默认值，非法值给出可定位的配置错误。 */
    private <E extends Enum<E>> E parseEnum(Class<E> type, String raw, E defaultValue,
                                            String column, ConfigKey key) {
        if (raw == null || raw.isEmpty()) {
            log.warn("Method [{}] has empty {}, fallback to default {}",
                    key, column, defaultValue);
            return defaultValue;
        }
        try {
            return Enum.valueOf(type, raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Invalid " + column + " [" + raw + "] for method [" + key +
                            "], expected one of " + java.util.Arrays.toString(type.getEnumConstants()), e);
        }
    }

    private String asString(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
