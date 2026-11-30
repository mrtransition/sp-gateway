package com.sp.gateway.admin.service;

import com.sp.gateway.admin.dto.CopyRequest;
import com.sp.gateway.admin.dto.MethodConfigRequest;
import com.sp.gateway.admin.dto.MethodConfigView;
import com.sp.gateway.admin.dto.MethodSummary;
import com.sp.gateway.admin.dto.PageResult;
import com.sp.gateway.admin.dto.ParamDefRequest;
import com.sp.gateway.admin.dto.ParamDefView;
import com.sp.gateway.exception.ConfigConflictException;
import com.sp.gateway.exception.ConfigNotFoundException;
import com.sp.gateway.executor.ProcedureExecutor;
import com.sp.gateway.metadata.OracleMetadataService;
import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.support.SqlTypeMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 配置表 SP_METHOD_CONFIG / SP_PARAM_DEF 的可视化管理服务。
 *
 * 多调用方：主键为 (CLIENT_CODE, METHOD_NAME)。
 * CLIENT_CODE='*' 为公共默认配置；查询详情时若指定调用方无专属行，
 * 会自动回退展示公共配置（并标记 fallback=true）。
 *
 * 所有写操作均在单个事务中完成：先保存方法主表，再整体替换参数定义，
 * 最后清理网关缓存，保证配置与运行时一致。
 */
@Service
public class MethodConfigService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(MethodConfigService.class);

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;

    private static final Set<String> BIND_MODES = new LinkedHashSet<>();
    private static final Set<String> RESULT_MODES = new LinkedHashSet<>();
    private static final Set<String> TRANSACTION_MODES = new LinkedHashSet<>();
    private static final Set<String> DIRECTIONS = new LinkedHashSet<>();

    static {
        BIND_MODES.add("METADATA");
        BIND_MODES.add("DECLARED");
        RESULT_MODES.add("CURSOR");
        RESULT_MODES.add("OUT_PARAMS");
        RESULT_MODES.add("NONE");
        TRANSACTION_MODES.add("NONE");
        TRANSACTION_MODES.add("SPRING");
        DIRECTIONS.add("IN");
        DIRECTIONS.add("OUT");
        DIRECTIONS.add("INOUT");
    }

    private final JdbcTemplate jdbcTemplate;
    /** SP_PARAM_DEF.ID 的取值方式缓存：true=序列，false=IDENTITY 自增；null=未探测。 */
    private volatile Boolean paramIdBySequence;
    private final OracleMetadataService metadataService;
    private final ProcedureExecutor executor;

    public MethodConfigService(@Qualifier("configJdbcTemplate") JdbcTemplate jdbcTemplate,
                               OracleMetadataService metadataService,
                               ProcedureExecutor executor) {
        this.jdbcTemplate = jdbcTemplate;
        this.metadataService = metadataService;
        this.executor = executor;
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    public PageResult<MethodSummary> list(String clientCode, String keyword,
                                          Boolean enabled, int page, int size) {
        int safePage = page <= 0 ? 1 : page;
        int safeSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();

        // 调用方筛选：传 '*' 只看公共配置；传具体编码只看该编码；不传则全部
        String client = trimToNull(clientCode);
        if (client != null) {
            where.append(" AND m.CLIENT_CODE = ?");
            args.add(ConfigKey.normalizeClient(client));
        }

        String q = trimToNull(keyword);
        if (q != null) {
            String like = "%" + escapeLike(q.toUpperCase(Locale.ROOT)) + "%";
            where.append(" AND (UPPER(m.METHOD_NAME) LIKE ? ESCAPE '\\'")
                 .append(" OR UPPER(NVL(m.PACKAGE_NAME,'')) LIKE ? ESCAPE '\\'")
                 .append(" OR UPPER(NVL(m.PROCEDURE_NAME,'')) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (enabled != null) {
            where.append(" AND m.ENABLED = ?");
            args.add(enabled ? "Y" : "N");
        }

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SP_METHOD_CONFIG m" + where, Long.class, args.toArray());
        long totalCount = total == null ? 0L : total;

        String sql = "SELECT * FROM ("
                + "  SELECT t.*, ROWNUM AS SP_RN FROM ("
                + "    SELECT m.CLIENT_CODE, m.METHOD_NAME, m.SCHEMA_NAME, m.PACKAGE_NAME, m.PROCEDURE_NAME, " +
                "           m.BIND_MODE, m.RESULT_MODE, m.TRANSACTION_MODE, m.ENABLED, m.REMARK, " +
                "           (SELECT COUNT(*) FROM SP_PARAM_DEF p " +
                "             WHERE p.CLIENT_CODE = m.CLIENT_CODE AND p.METHOD_NAME = m.METHOD_NAME) AS PARAM_COUNT " +
                "    FROM SP_METHOD_CONFIG m" + where +
                "    ORDER BY m.METHOD_NAME, m.CLIENT_CODE"
                + "  ) t WHERE ROWNUM <= ?"
                + ") WHERE SP_RN > ?";

        // Oracle 10g 兼容分页：先用 ROWNUM <= 上界截断，再过滤下界。
        // 不能写成 "ROWNUM > ? AND ROWNUM <= ?"，那样第一层过滤后 ROWNUM 会重新从 1 开始，永远取不到数据。
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add((long) safePage * safeSize);
        pageArgs.add((long) (safePage - 1) * safeSize);

        List<MethodSummary> items = jdbcTemplate.query(sql, pageArgs.toArray(), new MethodSummaryMapper());
        return new PageResult<>(items, totalCount, safePage, safeSize);
    }

    /**
     * 按调用方查看"实际生效"的配置列表。
     *
     * 返回该调用方的专属配置 + 回退自公共配置('*')的部分，
     * 用 inherited 标记来源，便于管理员确认某个调用方最终会调到哪里。
     */
    public PageResult<MethodSummary> listEffective(String clientCode, String keyword,
                                                   Boolean enabled, int page, int size) {
        int safePage = page <= 0 ? 1 : page;
        int safeSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        String client = ConfigKey.normalizeClient(clientCode);

        StringBuilder sql = new StringBuilder();
        sql.append("WITH EFF AS (")
           .append("  SELECT m.CLIENT_CODE AS SOURCE_CLIENT, m.METHOD_NAME, m.SCHEMA_NAME, ")
           .append("         m.PACKAGE_NAME, m.PROCEDURE_NAME, m.BIND_MODE, m.RESULT_MODE, ")
           .append("         m.TRANSACTION_MODE, m.ENABLED, m.REMARK ")
           .append("    FROM SP_METHOD_CONFIG m WHERE m.CLIENT_CODE = ? ")
           .append("  UNION ALL ")
           .append("  SELECT '*', m.METHOD_NAME, m.SCHEMA_NAME, m.PACKAGE_NAME, m.PROCEDURE_NAME, ")
           .append("         m.BIND_MODE, m.RESULT_MODE, m.TRANSACTION_MODE, m.ENABLED, m.REMARK ")
           .append("    FROM SP_METHOD_CONFIG m ")
           .append("   WHERE m.CLIENT_CODE = '*' ")
           .append("     AND NOT EXISTS (SELECT 1 FROM SP_METHOD_CONFIG o ")
           .append("                      WHERE o.CLIENT_CODE = ? AND o.METHOD_NAME = m.METHOD_NAME) ")
           .append(") ");

        List<Object> args = new ArrayList<>();
        args.add(client);
        args.add(client);

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        String q = trimToNull(keyword);
        if (q != null) {
            String like = "%" + escapeLike(q.toUpperCase(Locale.ROOT)) + "%";
            where.append(" AND (UPPER(e.METHOD_NAME) LIKE ? ESCAPE '\\'")
                 .append(" OR UPPER(NVL(e.PACKAGE_NAME,'')) LIKE ? ESCAPE '\\'")
                 .append(" OR UPPER(NVL(e.PROCEDURE_NAME,'')) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (enabled != null) {
            where.append(" AND e.ENABLED = ?");
            args.add(enabled ? "Y" : "N");
        }

        // COUNT 必须复用同一个 CTE，否则 EFF 未定义（ORA-00942 / 无效的列索引）
        Long total = jdbcTemplate.queryForObject(
                sql.toString() + "SELECT COUNT(*) FROM EFF e" + where,
                Long.class, args.toArray());
        long totalCount = total == null ? 0L : total;

        String select = "SELECT * FROM ("
                + "  SELECT t.*, ROWNUM AS SP_RN FROM ("
                + "    SELECT e.SOURCE_CLIENT, e.METHOD_NAME, e.SCHEMA_NAME, e.PACKAGE_NAME, "
                + "           e.PROCEDURE_NAME, e.BIND_MODE, e.RESULT_MODE, e.TRANSACTION_MODE, e.ENABLED, e.REMARK, "
                + "           (SELECT COUNT(*) FROM SP_PARAM_DEF p "
                + "             WHERE p.CLIENT_CODE = e.SOURCE_CLIENT AND p.METHOD_NAME = e.METHOD_NAME) AS PARAM_COUNT "
                + "    FROM EFF e" + where
                + "    ORDER BY e.METHOD_NAME"
                + "  ) t WHERE ROWNUM <= ?"
                + ") WHERE SP_RN > ?";

        // Oracle 10g 兼容分页（CTE 在 10g 可用；OFFSET/FETCH 需要 12c）
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add((long) safePage * safeSize);
        pageArgs.add((long) (safePage - 1) * safeSize);

        List<MethodSummary> items = jdbcTemplate.query(
                sql.toString() + select, pageArgs.toArray(), new EffectiveSummaryMapper());
        for (MethodSummary m : items) {
            // 来源与请求的调用方不同 => 该行是继承来的
            m.setInherited(!client.equals(m.getClientCode()));
        }
        return new PageResult<>(items, totalCount, safePage, safeSize);
    }

    /** 兼容旧调用：不按调用方过滤。 */

    public PageResult<MethodSummary> list(String keyword, Boolean enabled, int page, int size) {
        return list(null, keyword, enabled, page, size);
    }

    /**
     * 全量导出用：返回所有方法及其参数定义（配置表规模通常为几十到几百行，
     * 这里按方法逐个加载参数，换取与详情接口完全一致的对象结构）。
     */
    public List<MethodConfigView> listAll() {
        List<MethodConfigView> methods = jdbcTemplate.query(
                "SELECT CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME, BIND_MODE, " +
                "       RESULT_MODE, TRANSACTION_MODE, ENABLED, REMARK " +
                "FROM SP_METHOD_CONFIG ORDER BY METHOD_NAME, CLIENT_CODE",
                new MethodConfigViewMapper());
        for (MethodConfigView m : methods) {
            m.setParams(loadParams(m.getClientCode(), m.getMethodName()));
            m.setParamCount(m.getParams().size());
        }
        return methods;
    }

    /** 配置中出现的调用方编码列表（含 '*'）。 */
    public List<String> listClients() {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT CLIENT_CODE FROM SP_METHOD_CONFIG ORDER BY CLIENT_CODE",
                String.class);
    }

    /**
     * 按调用方统计"实际生效"的配置（专属 + 回退到公共、且未被专属覆盖的部分）。
     * 不传调用方时退化为全表统计。
     */
    public Map<String, Object> stats(String clientCode) {
        if (clientCode == null || clientCode.trim().isEmpty()) {
            return stats();
        }
        String client = ConfigKey.normalizeClient(clientCode);
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "WITH EFF AS (" +
                "  SELECT m.CLIENT_CODE AS SRC, m.METHOD_NAME, m.BIND_MODE, m.RESULT_MODE, m.ENABLED " +
                "    FROM SP_METHOD_CONFIG m WHERE m.CLIENT_CODE = ? " +
                "  UNION ALL " +
                "  SELECT '*', m.METHOD_NAME, m.BIND_MODE, m.RESULT_MODE, m.ENABLED " +
                "    FROM SP_METHOD_CONFIG m WHERE m.CLIENT_CODE = '*' " +
                "     AND NOT EXISTS (SELECT 1 FROM SP_METHOD_CONFIG o " +
                "                      WHERE o.CLIENT_CODE = ? AND o.METHOD_NAME = m.METHOD_NAME) " +
                ") " +
                "SELECT COUNT(*) AS TOTAL, " +
                "       NVL(SUM(CASE WHEN SRC <> '*' THEN 1 ELSE 0 END), 0) AS OVERRIDES, " +
                "       NVL(SUM(CASE WHEN ENABLED = 'Y' THEN 1 ELSE 0 END), 0) AS ENABLED, " +
                "       NVL(SUM(CASE WHEN BIND_MODE = 'DECLARED' THEN 1 ELSE 0 END), 0) AS DECLARED, " +
                "       NVL(SUM(CASE WHEN BIND_MODE = 'METADATA' THEN 1 ELSE 0 END), 0) AS METADATA, " +
                "       NVL(SUM(CASE WHEN RESULT_MODE = 'CURSOR' THEN 1 ELSE 0 END), 0) AS CURSOR, " +
                "       NVL(SUM(CASE WHEN RESULT_MODE = 'OUT_PARAMS' THEN 1 ELSE 0 END), 0) AS OUT_PARAMS, " +
                "       NVL(SUM(CASE WHEN RESULT_MODE = 'NONE' THEN 1 ELSE 0 END), 0) AS NONE_RESULT " +
                "FROM EFF",
                client, client);

        long total = toLong(row.get("TOTAL"));
        long enabled = toLong(row.get("ENABLED"));
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("scope", client);
        stats.put("methods", total);
        stats.put("overrides", toLong(row.get("OVERRIDES")));
        stats.put("enabled", enabled);
        stats.put("disabled", total - enabled);
        stats.put("declared", toLong(row.get("DECLARED")));
        stats.put("metadata", toLong(row.get("METADATA")));
        stats.put("cursor", toLong(row.get("CURSOR")));
        stats.put("outParams", toLong(row.get("OUT_PARAMS")));
        stats.put("noneResult", toLong(row.get("NONE_RESULT")));
        return stats;
    }

    /** 配置台概览指标。 */
    public Map<String, Object> stats() {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS TOTAL, " +
                "       COUNT(DISTINCT CLIENT_CODE) AS CLIENTS, " +
                "       COUNT(DISTINCT METHOD_NAME) AS DISTINCT_METHODS, " +
                "       NVL(SUM(CASE WHEN CLIENT_CODE <> '*' THEN 1 ELSE 0 END), 0) AS OVERRIDES, " +
                "       NVL(SUM(CASE WHEN ENABLED = 'Y' THEN 1 ELSE 0 END), 0) AS ENABLED, " +
                "       NVL(SUM(CASE WHEN BIND_MODE = 'DECLARED' THEN 1 ELSE 0 END), 0) AS DECLARED, " +
                "       NVL(SUM(CASE WHEN BIND_MODE = 'METADATA' THEN 1 ELSE 0 END), 0) AS METADATA, " +
                "       NVL(SUM(CASE WHEN RESULT_MODE = 'CURSOR' THEN 1 ELSE 0 END), 0) AS CURSOR, " +
                "       NVL(SUM(CASE WHEN RESULT_MODE = 'OUT_PARAMS' THEN 1 ELSE 0 END), 0) AS OUT_PARAMS, " +
                "       NVL(SUM(CASE WHEN RESULT_MODE = 'NONE' THEN 1 ELSE 0 END), 0) AS NONE_RESULT " +
                "FROM SP_METHOD_CONFIG");
        Long paramTotal = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SP_PARAM_DEF", Long.class);

        long total = toLong(row.get("TOTAL"));
        long enabled = toLong(row.get("ENABLED"));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("methods", total);
        stats.put("clients", toLong(row.get("CLIENTS")));
        stats.put("distinctMethods", toLong(row.get("DISTINCT_METHODS")));
        stats.put("overrides", toLong(row.get("OVERRIDES")));
        stats.put("enabled", enabled);
        stats.put("disabled", total - enabled);
        stats.put("declared", toLong(row.get("DECLARED")));
        stats.put("metadata", toLong(row.get("METADATA")));
        stats.put("cursor", toLong(row.get("CURSOR")));
        stats.put("outParams", toLong(row.get("OUT_PARAMS")));
        stats.put("noneResult", toLong(row.get("NONE_RESULT")));
        stats.put("params", paramTotal == null ? 0L : paramTotal);
        return stats;
    }

    private long toLong(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    /**
     * 取方法详情。
     * 指定调用方但无专属行时，回退返回公共配置，并在结果中标记 fallback=true，
     * 便于管理界面明确告知「这是继承来的公共配置，不是本调用方专属」。
     */
    public MethodConfigView get(String clientCode, String methodName) {
        String name = requireText(methodName, "methodName");
        String client = ConfigKey.normalizeClient(clientCode);

        List<MethodConfigView> list = jdbcTemplate.query(
                "SELECT CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME, BIND_MODE, " +
                "       RESULT_MODE, TRANSACTION_MODE, ENABLED, REMARK " +
                "FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                new Object[]{client, name}, new MethodConfigViewMapper());

        boolean fallback = false;
        if (list.isEmpty() && !ConfigKey.DEFAULT_CLIENT.equals(client)) {
            list = jdbcTemplate.query(
                    "SELECT CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME, BIND_MODE, " +
                    "       RESULT_MODE, TRANSACTION_MODE, ENABLED, REMARK " +
                    "FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                    new Object[]{ConfigKey.DEFAULT_CLIENT, name}, new MethodConfigViewMapper());
            fallback = !list.isEmpty();
        }

        if (list.isEmpty()) {
            throw new ConfigNotFoundException("方法配置不存在: " + client + "." + name);
        }

        MethodConfigView view = list.get(0);
        view.setRequestedClientCode(client);
        view.setFallback(fallback);
        view.setParams(loadParams(view.getClientCode(), name));
        view.setParamCount(view.getParams().size());
        return view;
    }

    /** 兼容旧调用：直接取公共配置。 */
    public MethodConfigView get(String methodName) {
        return get(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    private List<ParamDefView> loadParams(String clientCode, String methodName) {
        return jdbcTemplate.query(
                "SELECT ID, PARAM_NAME, API_NAME, PARAM_DIRECTION, SQL_TYPE, API_TYPE, POSITION, REQUIRED " +
                "FROM SP_PARAM_DEF WHERE CLIENT_CODE = ? AND METHOD_NAME = ? " +
                "ORDER BY CASE WHEN POSITION IS NULL THEN 1 ELSE 0 END, POSITION, ID",
                new Object[]{clientCode, methodName}, new ParamDefViewMapper());
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    @Transactional
    public MethodConfigView save(MethodConfigRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        normalizeAndValidate(request);

        String client = ConfigKey.normalizeClient(request.getClientCode());
        String target = request.getMethodName();

        // originalMethodName 为空表示新建；originalClientCode 为空表示沿用同一调用方
        String original = trimToNull(request.getOriginalMethodName());
        String originalClient = original == null ? null
                : ConfigKey.normalizeClient(request.getOriginalClientCode());

        if (original == null) {
            if (exists(client, target)) {
                throw new ConfigConflictException(
                        "方法配置已存在: " + client + "." + target + "（同一调用方下方法名不能重复）");
            }
            insertMethod(client, target, request);
        } else {
            if (!exists(originalClient, original)) {
                throw new ConfigNotFoundException("方法配置不存在: " + originalClient + "." + original);
            }
            if (originalClient.equals(client) && original.equals(target)) {
                updateMethod(client, target, request);
            } else {
                // 重命名 或 更换调用方：插入新复合键行，迁移参数，再删旧行（满足外键约束）
                if (exists(client, target)) {
                    throw new ConfigConflictException(
                            "方法配置已存在: " + client + "." + target);
                }
                insertMethod(client, target, request);
                jdbcTemplate.update(
                        "UPDATE SP_PARAM_DEF SET CLIENT_CODE = ?, METHOD_NAME = ? " +
                        "WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                        client, target, originalClient, original);
                jdbcTemplate.update(
                        "DELETE FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                        originalClient, original);
                executor.invalidate(originalClient, original);
            }
        }

        // 参数整体替换（只影响本次的复合键，不会波及其他调用方）
        jdbcTemplate.update(
                "DELETE FROM SP_PARAM_DEF WHERE CLIENT_CODE = ? AND METHOD_NAME = ?", client, target);
        insertParams(client, target, request.getParams());

        executor.invalidate(client, target);
        // 公共配置变更可能影响所有回退到它的调用方，需要整方法清理
        if (ConfigKey.DEFAULT_CLIENT.equals(client)) {
            executor.invalidate(target);
        }
        return get(client, target);
    }

    @Transactional
    public void delete(String clientCode, String methodName) {
        String name = requireText(methodName, "methodName");
        String client = ConfigKey.normalizeClient(clientCode);
        if (!exists(client, name)) {
            throw new ConfigNotFoundException("方法配置不存在: " + client + "." + name);
        }
        jdbcTemplate.update(
                "DELETE FROM SP_PARAM_DEF WHERE CLIENT_CODE = ? AND METHOD_NAME = ?", client, name);
        jdbcTemplate.update(
                "DELETE FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?", client, name);
        executor.invalidate(client, name);
        if (ConfigKey.DEFAULT_CLIENT.equals(client)) {
            executor.invalidate(name);
        }
    }

    @Transactional
    public MethodConfigView toggle(String clientCode, String methodName, boolean enabled) {
        String name = requireText(methodName, "methodName");
        String client = ConfigKey.normalizeClient(clientCode);
        int updated = jdbcTemplate.update(
                "UPDATE SP_METHOD_CONFIG SET ENABLED = ? WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                enabled ? "Y" : "N", client, name);
        if (updated == 0) {
            throw new ConfigNotFoundException("方法配置不存在: " + client + "." + name);
        }
        executor.invalidate(client, name);
        if (ConfigKey.DEFAULT_CLIENT.equals(client)) {
            executor.invalidate(name);
        }
        return get(client, name);
    }

    /**
     * 复制配置。支持两种用法：
     * 1. 复制给另一个调用方（targetClientCode 不同）——最常用，
     *    从公共配置复制出一份调用方专属覆盖；
     * 2. 复制为同调用方下的新方法名。
     */
    @Transactional
    public MethodConfigView copy(String sourceClientCode, String sourceMethodName, CopyRequest request) {
        String sourceClient = ConfigKey.normalizeClient(sourceClientCode);
        String source = requireText(sourceMethodName, "sourceMethodName");
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String newName = requireText(request.getNewMethodName(), "newMethodName");
        validateMethodName(newName);
        String targetClient = ConfigKey.normalizeClient(
                trimToNull(request.getTargetClientCode()) == null
                        ? sourceClient : request.getTargetClientCode());

        // 源配置：无专属行时允许从公共配置复制
        MethodConfigView src = get(sourceClient, source);
        if (exists(targetClient, newName)) {
            throw new ConfigConflictException("方法配置已存在: " + targetClient + "." + newName);
        }

        MethodConfigRequest req = new MethodConfigRequest();
        req.setClientCode(targetClient);
        req.setMethodName(newName);
        req.setSchemaName(src.getSchemaName());
        req.setPackageName(src.getPackageName());
        req.setProcedureName(src.getProcedureName());
        req.setBindMode(src.getBindMode());
        req.setResultMode(src.getResultMode());
        req.setTransactionMode(src.getTransactionMode());
        req.setEnabled(src.isEnabled());
        req.setRemark(src.getRemark());

        List<ParamDefRequest> params = new ArrayList<>();
        for (ParamDefView p : src.getParams()) {
            ParamDefRequest pr = new ParamDefRequest();
            pr.setParamName(p.getParamName());
            pr.setApiName(p.getApiName());
            pr.setParamDirection(p.getParamDirection());
            pr.setSqlType(p.getSqlType());
            pr.setApiType(p.getApiType());
            pr.setPosition(p.getPosition());
            pr.setRequired(p.isRequired());
            params.add(pr);
        }
        req.setParams(params);
        return save(req);
    }

    /** 刷新单个方法的网关缓存（跨调用方全清）。 */
    public void refresh(String methodName) {
        executor.invalidate(requireText(methodName, "methodName"));
    }

    /** 刷新全部网关缓存。 */
    public void refreshAll() {
        executor.invalidateAll();
    }

    // ------------------------------------------------------------------
    // 元数据辅助
    // ------------------------------------------------------------------

    public List<String> listPackages(String owner) {
        String o = requireText(owner, "owner").toUpperCase(Locale.ROOT);
        return jdbcTemplate.queryForList(
                "SELECT OBJECT_NAME FROM ALL_OBJECTS " +
                "WHERE OWNER = ? AND OBJECT_TYPE = 'PACKAGE' ORDER BY OBJECT_NAME",
                String.class, o);
    }

    public List<String> listProcedures(String owner, String packageName) {
        String o = requireText(owner, "owner").toUpperCase(Locale.ROOT);
        String pkg = trimToNull(packageName);
        if (pkg == null) {
            return jdbcTemplate.queryForList(
                    "SELECT OBJECT_NAME FROM ALL_OBJECTS " +
                    "WHERE OWNER = ? AND OBJECT_TYPE = 'PROCEDURE' ORDER BY OBJECT_NAME",
                    String.class, o);
        }
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT PROCEDURE_NAME FROM ALL_PROCEDURES " +
                "WHERE OWNER = ? AND OBJECT_NAME = ? AND PROCEDURE_NAME IS NOT NULL " +
                "ORDER BY PROCEDURE_NAME",
                String.class, o, pkg.toUpperCase(Locale.ROOT));
    }

    public List<Map<String, Object>> draftParams(String owner, String packageName, String procedureName) {
        String pkg = trimToNull(packageName);
        return metadataService.generateParamDraft(
                requireText(owner, "owner").toUpperCase(Locale.ROOT),
                pkg == null ? null : pkg.toUpperCase(Locale.ROOT),
                requireText(procedureName, "procedureName").toUpperCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    private boolean exists(String clientCode, String methodName) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SP_METHOD_CONFIG WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                Long.class, clientCode, methodName);
        return count != null && count > 0;
    }

    private void insertMethod(String clientCode, String methodName, MethodConfigRequest req) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO SP_METHOD_CONFIG " +
                    "(CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME, BIND_MODE, " +
                    " RESULT_MODE, TRANSACTION_MODE, ENABLED, REMARK) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    clientCode,
                    methodName,
                    trimToNull(req.getSchemaName()),
                    trimToNull(req.getPackageName()),
                    req.getProcedureName(),
                    req.getBindMode(),
                    req.getResultMode(),
                    req.getTransactionMode(),
                    Boolean.FALSE.equals(req.getEnabled()) ? "N" : "Y",
                    trimToNull(req.getRemark()));
        } catch (DuplicateKeyException e) {
            throw new ConfigConflictException("方法配置已存在: " + clientCode + "." + methodName);
        }
    }

    private void updateMethod(String clientCode, String methodName, MethodConfigRequest req) {
        jdbcTemplate.update(
                "UPDATE SP_METHOD_CONFIG SET SCHEMA_NAME = ?, PACKAGE_NAME = ?, PROCEDURE_NAME = ?, " +
                " BIND_MODE = ?, RESULT_MODE = ?, TRANSACTION_MODE = ?, ENABLED = ?, REMARK = ? " +
                "WHERE CLIENT_CODE = ? AND METHOD_NAME = ?",
                trimToNull(req.getSchemaName()),
                trimToNull(req.getPackageName()),
                req.getProcedureName(),
                req.getBindMode(),
                req.getResultMode(),
                req.getTransactionMode(),
                Boolean.FALSE.equals(req.getEnabled()) ? "N" : "Y",
                trimToNull(req.getRemark()),
                clientCode,
                methodName);
    }

    private void insertParams(String clientCode, String methodName, List<ParamDefRequest> params) {
        if (params == null || params.isEmpty()) {
            return;
        }
        boolean bySequence = useSequenceForParamId();
        int index = 0;
        for (ParamDefRequest p : params) {
            index++;
            int position = p.getPosition() == null ? index : p.getPosition();
            String sql;
            Object[] args;
            if (bySequence) {
                // 10g 兼容建表：无 IDENTITY 列，主键显式取序列
                sql = "INSERT INTO SP_PARAM_DEF " +
                      "(ID, CLIENT_CODE, METHOD_NAME, PARAM_NAME, API_NAME, PARAM_DIRECTION, " +
                      " SQL_TYPE, API_TYPE, POSITION, REQUIRED) " +
                      "VALUES (SEQ_SP_PARAM_DEF.NEXTVAL, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                args = new Object[]{clientCode, methodName, p.getParamName(),
                        trimToNullStatic(p.getApiName()), p.getParamDirection(), p.getSqlType(),
                        trimToNullStatic(p.getApiType()), position,
                        Boolean.TRUE.equals(p.getRequired()) ? "Y" : "N"};
            } else {
                // 存量库（12c+ 建表）的 ID 仍是 IDENTITY 列，不能显式写序列（序列可能不存在）
                sql = "INSERT INTO SP_PARAM_DEF " +
                      "(CLIENT_CODE, METHOD_NAME, PARAM_NAME, API_NAME, PARAM_DIRECTION, " +
                      " SQL_TYPE, API_TYPE, POSITION, REQUIRED) " +
                      "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
                args = new Object[]{clientCode, methodName, p.getParamName(),
                        trimToNullStatic(p.getApiName()), p.getParamDirection(), p.getSqlType(),
                        trimToNullStatic(p.getApiType()), position,
                        Boolean.TRUE.equals(p.getRequired()) ? "Y" : "N"};
            }
            jdbcTemplate.update(sql, args);
        }
    }

    /**
     * 判断当前库该用序列还是 IDENTITY 自增。
     *
     * <p>两种建表方式都要支持：
     * <ul>
     *   <li>新库按 10g 兼容 DDL 建表 → 有 {@code SEQ_SP_PARAM_DEF}，ID 不是 IDENTITY；</li>
     *   <li>存量库曾按 12c DDL 建表 → ID 是 IDENTITY 列，没有序列。</li>
     * </ul>
     * 硬编码任一种都会让另一类库无法保存配置，因此运行期探测并缓存结果。
     * 探测失败时默认"不用序列"，因为那是更保守的存量行为。
     */
    private boolean useSequenceForParamId() {
        Boolean cached = paramIdBySequence;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (paramIdBySequence != null) {
                return paramIdBySequence;
            }
            boolean bySequence = false;
            try {
                Long cnt = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM USER_SEQUENCES WHERE SEQUENCE_NAME = 'SEQ_SP_PARAM_DEF'",
                        Long.class);
                bySequence = cnt != null && cnt > 0;
            } catch (RuntimeException e) {
                log.warn("Failed to detect SEQ_SP_PARAM_DEF, fallback to identity insert: {}",
                        e.getMessage());
            }
            paramIdBySequence = bySequence;
            return bySequence;
        }
    }

    /** 归一化调用方编码（去空白、转大写）后执行完整校验。 */
    static void normalizeAndValidate(MethodConfigRequest req) {
        req.setClientCode(ConfigKey.normalizeClient(req.getClientCode()));
        if (req.getClientCode().length() > 50) {
            throw new IllegalArgumentException("clientCode 长度不能超过 50");
        }
        runValidation(req);
    }

    /** 校验规则抽出为静态方法，便于管理端预览与单元测试复用。 */
    static void runValidation(MethodConfigRequest req) {
        req.setMethodName(requireTextStatic(req.getMethodName(), "methodName"));
        validateMethodName(resolveClientForValidate(req), req.getMethodName());
        req.setProcedureName(requireTextStatic(req.getProcedureName(), "procedureName"));
        if (req.getProcedureName().length() > 100) {
            throw new IllegalArgumentException("procedureName 长度不能超过 100");
        }
        req.setSchemaName(trimToNullStatic(req.getSchemaName()));
        req.setPackageName(trimToNullStatic(req.getPackageName()));
        if (req.getSchemaName() != null && req.getSchemaName().length() > 30) {
            throw new IllegalArgumentException("schemaName 长度不能超过 30");
        }
        if (req.getPackageName() != null && req.getPackageName().length() > 30) {
            throw new IllegalArgumentException("packageName 长度不能超过 30");
        }
        if (req.getRemark() != null && req.getRemark().length() > 500) {
            throw new IllegalArgumentException("remark 长度不能超过 500");
        }

        req.setBindMode(normalizeEnumStatic(req.getBindMode(), BIND_MODES, "bindMode", "METADATA"));
        req.setResultMode(normalizeEnumStatic(req.getResultMode(), RESULT_MODES, "resultMode", "CURSOR"));
        req.setTransactionMode(normalizeEnumStatic(req.getTransactionMode(), TRANSACTION_MODES,
                "transactionMode", "NONE"));
        if (req.getEnabled() == null) {
            req.setEnabled(Boolean.TRUE);
        }

        List<ParamDefRequest> params = req.getParams();
        if (params == null) {
            params = Collections.emptyList();
            req.setParams(params);
        }
        Set<String> seen = new LinkedHashSet<>();
        Set<String> seenApi = new LinkedHashSet<>();
        for (int i = 0; i < params.size(); i++) {
            ParamDefRequest p = params.get(i);
            if (p == null) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 个参数定义为空");
            }
            p.setParamName(requireTextStatic(p.getParamName(), "params[" + i + "].paramName"));
            if (p.getParamName().length() > 100) {
                throw new IllegalArgumentException("参数名长度不能超过 100: " + p.getParamName());
            }
            String key = p.getParamName().toUpperCase(Locale.ROOT);
            if (!seen.add(key)) {
                throw new IllegalArgumentException("参数名重复: " + p.getParamName());
            }

            // 对外参数名：可留空（等价于与过程参数名相同）
            p.setApiName(trimToNullStatic(p.getApiName()));
            if (p.getApiName() != null) {
                if (p.getApiName().length() > 100) {
                    throw new IllegalArgumentException(
                            "对外参数名长度不能超过 100: " + p.getApiName());
                }
                String apiKey = p.getApiName().toUpperCase(Locale.ROOT);
                if (!seenApi.add(apiKey)) {
                    throw new IllegalArgumentException("对外参数名重复: " + p.getApiName());
                }
            }

            p.setParamDirection(normalizeEnumStatic(p.getParamDirection(), DIRECTIONS,
                    "params[" + i + "].paramDirection", "IN"));
            p.setSqlType(requireTextStatic(p.getSqlType(), "params[" + i + "].sqlType"));
            if (p.getSqlType().length() > 50) {
                throw new IllegalArgumentException("sqlType 长度不能超过 50: " + p.getSqlType());
            }

            // 对外类型：可留空（等价于沿用过程类型）
            p.setApiType(trimToNullStatic(p.getApiType()));
            if (p.getApiType() != null) {
                if (p.getApiType().length() > 50) {
                    throw new IllegalArgumentException(
                            "对外类型长度不能超过 50: " + p.getApiType());
                }
                if (SqlTypeMapper.isCursorType(p.getApiType())) {
                    // 游标只在过程侧有意义，对外暴露成游标类型无法序列化为 JSON
                    throw new IllegalArgumentException(
                            "对外类型不能为 CURSOR（仅过程侧可用）: " + p.getParamName());
                }
            }

            if (SqlTypeMapper.isCursorType(p.getSqlType())
                    && !"OUT".equalsIgnoreCase(p.getParamDirection())) {
                throw new IllegalArgumentException("CURSOR 参数方向必须为 OUT: " + p.getParamName());
            }
            if (p.getPosition() != null && p.getPosition() < 1) {
                throw new IllegalArgumentException("参数位置必须大于 0: " + p.getParamName());
            }
            if (p.getRequired() == null) {
                p.setRequired(!"OUT".equalsIgnoreCase(p.getParamDirection()));
            }
        }

        // 对外名与过程名交叉冲突检查：
        // 若 A 的对外名等于 B 的过程名，入参翻译会产生歧义（到底是给 A 还是给 B），必须拒绝。
        for (ParamDefRequest p : params) {
            if (p.getApiName() == null) {
                continue;
            }
            String apiKey = p.getApiName().toUpperCase(Locale.ROOT);
            String procKey = p.getParamName().toUpperCase(Locale.ROOT);
            if (!apiKey.equals(procKey) && seen.contains(apiKey)) {
                throw new IllegalArgumentException(
                        "对外参数名 [" + p.getApiName() + "] 与另一个参数的过程名冲突，"
                                + "会造成绑定歧义");
            }
        }

        // DECLARED 模式必须声明全部参数：没有参数时 SimpleJdbcCall 会生成空调用签名，
        // 与“参数全部走元数据发现”的 METADATA 模式混淆。
        if ("DECLARED".equals(req.getBindMode()) && params.isEmpty()) {
            throw new IllegalArgumentException("BIND_MODE=DECLARED 时必须配置参数定义");
        }

        if ("CURSOR".equals(req.getResultMode())) {
            boolean hasCursor = false;
            for (ParamDefRequest p : params) {
                if (SqlTypeMapper.isCursorType(p.getSqlType())
                        && "OUT".equalsIgnoreCase(p.getParamDirection())) {
                    hasCursor = true;
                    break;
                }
            }
            if (!hasCursor) {
                throw new IllegalArgumentException("RESULT_MODE=CURSOR 时必须至少配置一个 OUT CURSOR 参数");
            }
        }
    }

    private static String resolveClientForValidate(MethodConfigRequest req) {
        return ConfigKey.normalizeClient(req.getClientCode());
    }

    static void validateMethodName(String methodName) {
        if (methodName.length() > 100) {
            throw new IllegalArgumentException("methodName 长度不能超过 100");
        }
        if ("*".equals(methodName) || !methodName.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException(
                    "methodName 只能包含字母、数字、下划线、点和连字符，且不能为 *");
        }
    }

    private static void validateMethodName(String clientCode, String methodName) {
        validateMethodName(methodName);
    }

    private static String normalizeEnumStatic(String value, Set<String> allowed,
                                              String field, String defaultValue) {
        String v = trimToNullStatic(value);
        if (v == null) {
            return defaultValue;
        }
        String upper = v.toUpperCase(Locale.ROOT);
        if (!allowed.contains(upper)) {
            throw new IllegalArgumentException(field + " 取值必须是 " + allowed + " 之一");
        }
        return upper;
    }

    private static String requireTextStatic(String value, String field) {
        String v = trimToNullStatic(value);
        if (v == null) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        return v;
    }

    private String requireText(String value, String field) {
        return requireTextStatic(value, field);
    }

    private static String trimToNullStatic(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        return v.isEmpty() ? null : v;
    }

    private String trimToNull(String value) {
        return trimToNullStatic(value);
    }

    private String escapeLike(String value) {
        return value.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    // ------------------------------------------------------------------
    // RowMapper
    // ------------------------------------------------------------------

    private static final class MethodSummaryMapper implements RowMapper<MethodSummary> {
        @Override
        public MethodSummary mapRow(ResultSet rs, int rowNum) throws SQLException {
            MethodSummary m = new MethodSummary();
            String src = rs.getString("CLIENT_CODE");
            m.setClientCode(src);
            m.setMethodName(rs.getString("METHOD_NAME"));
            m.setSchemaName(rs.getString("SCHEMA_NAME"));
            m.setPackageName(rs.getString("PACKAGE_NAME"));
            m.setProcedureName(rs.getString("PROCEDURE_NAME"));
            m.setBindMode(rs.getString("BIND_MODE"));
            m.setResultMode(rs.getString("RESULT_MODE"));
            m.setTransactionMode(rs.getString("TRANSACTION_MODE"));
            m.setEnabled("Y".equalsIgnoreCase(rs.getString("ENABLED")));
            m.setRemark(rs.getString("REMARK"));
            m.setParamCount(rs.getInt("PARAM_COUNT"));
            return m;
        }
    }

    /** 回退视图：列名是 SOURCE_CLIENT（实际生效配置的来源调用方）。 */
    private static final class EffectiveSummaryMapper implements RowMapper<MethodSummary> {
        @Override
        public MethodSummary mapRow(ResultSet rs, int rowNum) throws SQLException {
            MethodSummary m = new MethodSummary();
            m.setClientCode(rs.getString("SOURCE_CLIENT"));
            m.setMethodName(rs.getString("METHOD_NAME"));
            m.setSchemaName(rs.getString("SCHEMA_NAME"));
            m.setPackageName(rs.getString("PACKAGE_NAME"));
            m.setProcedureName(rs.getString("PROCEDURE_NAME"));
            m.setBindMode(rs.getString("BIND_MODE"));
            m.setResultMode(rs.getString("RESULT_MODE"));
            m.setTransactionMode(rs.getString("TRANSACTION_MODE"));
            m.setEnabled("Y".equalsIgnoreCase(rs.getString("ENABLED")));
            m.setRemark(rs.getString("REMARK"));
            m.setParamCount(rs.getInt("PARAM_COUNT"));
            return m;
        }
    }

    private static final class MethodConfigViewMapper implements RowMapper<MethodConfigView> {
        @Override
        public MethodConfigView mapRow(ResultSet rs, int rowNum) throws SQLException {
            MethodConfigView m = new MethodConfigView();
            String src = rs.getString("CLIENT_CODE");
            m.setClientCode(src);
            m.setMethodName(rs.getString("METHOD_NAME"));
            m.setSchemaName(rs.getString("SCHEMA_NAME"));
            m.setPackageName(rs.getString("PACKAGE_NAME"));
            m.setProcedureName(rs.getString("PROCEDURE_NAME"));
            m.setBindMode(rs.getString("BIND_MODE"));
            m.setResultMode(rs.getString("RESULT_MODE"));
            m.setTransactionMode(rs.getString("TRANSACTION_MODE"));
            m.setEnabled("Y".equalsIgnoreCase(rs.getString("ENABLED")));
            m.setRemark(rs.getString("REMARK"));
            return m;
        }
    }

    private static final class ParamDefViewMapper implements RowMapper<ParamDefView> {
        @Override
        public ParamDefView mapRow(ResultSet rs, int rowNum) throws SQLException {
            ParamDefView p = new ParamDefView();
            p.setId(rs.getLong("ID"));
            p.setParamName(rs.getString("PARAM_NAME"));
            p.setApiName(rs.getString("API_NAME"));
            p.setParamDirection(rs.getString("PARAM_DIRECTION"));
            p.setSqlType(rs.getString("SQL_TYPE"));
            p.setApiType(rs.getString("API_TYPE"));
            int pos = rs.getInt("POSITION");
            p.setPosition(rs.wasNull() ? null : pos);
            p.setRequired("Y".equalsIgnoreCase(rs.getString("REQUIRED")));
            return p;
        }
    }
}
