package com.sp.gateway.admin.service;

import com.sp.gateway.admin.dto.MethodConfigView;
import com.sp.gateway.admin.dto.ParamDefView;
import com.sp.gateway.plan.ConfigKey;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 将配置表内容导出为可重复执行的 Oracle SQL 脚本。
 *
 * 多调用方：每条配置以 (CLIENT_CODE, METHOD_NAME) 为键，
 * MERGE 与参数重建都限定在该复合键内，避免导出脚本误改其他调用方的配置。
 */
@Component
public class ConfigSqlExporter {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String METHOD_COLUMNS =
            "CLIENT_CODE, METHOD_NAME, SCHEMA_NAME, PACKAGE_NAME, PROCEDURE_NAME, BIND_MODE, "
            + "RESULT_MODE, TRANSACTION_MODE, ENABLED, REMARK";

    /**
     * 参数插入列清单（不包含 ID）。
     *
     * <p>导出脚本可能在两种结构的库上执行：
     * <ul>
     *   <li>12c+ 存量库：ID 是 IDENTITY 列，自动生成；</li>
     *   <li>10g 兼容库：ID 由 {@code TRG_SP_PARAM_DEF_ID} 触发器从序列取值。</li>
     * </ul>
     * 两种情况都不需要脚本显式提供 ID，因此这里统一省略该列，脚本可同时适用于两类库。
     * 若目标库既无 IDENTITY 又无触发器，执行前请先创建触发器（见 schema-sp-config.sql）。
     */
    private static final String PARAM_COLUMNS =
            "(CLIENT_CODE, METHOD_NAME, PARAM_NAME, API_NAME, PARAM_DIRECTION, "
            + "SQL_TYPE, API_TYPE, POSITION, REQUIRED)";

    public String export(List<MethodConfigView> methods) {
        int paramTotal = 0;
        if (methods != null) {
            for (MethodConfigView m : methods) {
                paramTotal += m.getParams() == null ? 0 : m.getParams().size();
            }
        }

        StringBuilder sb = new StringBuilder(2048);
        sb.append("-- ============================================================\n");
        sb.append("-- sp-gateway 配置导出：SP_METHOD_CONFIG / SP_PARAM_DEF\n");
        sb.append("-- 生成时间: ").append(LocalDateTime.now().format(TS)).append('\n');
        sb.append("-- 配置行数: ").append(methods == null ? 0 : methods.size())
          .append("，参数数: ").append(paramTotal).append('\n');
        sb.append("-- 执行方式: sqlplus <user>/<pwd> @script.sql\n");
        sb.append("-- 执行后请刷新网关缓存: POST /actuator/sp-refresh/*\n");
        sb.append("-- 脚本可重复执行（按 CLIENT_CODE + METHOD_NAME 做 MERGE，参数整体重建）\n");
        sb.append("-- CLIENT_CODE='*' 为公共默认配置\n");
        sb.append("-- 参数 INSERT 不含 ID：12c+ 库由 IDENTITY 自动生成，"
                + "10g 库由 TRG_SP_PARAM_DEF_ID 触发器从 SEQ_SP_PARAM_DEF 取值\n");
        sb.append("-- ============================================================\n\n");
        sb.append("SET DEFINE OFF;\n");
        // 含中文时 sqlplus 依赖 NLS_LANG：客户端字符集必须与数据库一致，
        // 否则会按错误编码写入，造成双重编码乱码且不报错。
        sb.append("-- 含中文时请确认客户端字符集与数据库一致，例如：\n");
        sb.append("--   Linux:   export NLS_LANG=AMERICAN_AMERICA.ZHS16GBK\n");
        sb.append("--   Windows: set NLS_LANG=AMERICAN_AMERICA.ZHS16GBK\n\n");

        if (methods == null || methods.isEmpty()) {
            sb.append("-- 当前没有任何方法配置\n\nCOMMIT;\n");
            return sb.toString();
        }

        int index = 0;
        for (MethodConfigView m : methods) {
            index++;
            appendMethod(sb, m, index, methods.size());
        }

        sb.append("COMMIT;\n");
        return sb.toString();
    }

    public String export(MethodConfigView method) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("-- ============================================================\n");
        sb.append("-- sp-gateway 单方法配置\n");
        sb.append("-- 生成时间: ").append(LocalDateTime.now().format(TS)).append('\n');
        sb.append("-- 脚本可重复执行（按 CLIENT_CODE + METHOD_NAME 做 MERGE，参数整体重建）\n");
        sb.append("-- ============================================================\n\n");
        sb.append("SET DEFINE OFF;\n\n");
        appendMethod(sb, method, 1, 1);
        sb.append("COMMIT;\n");
        return sb.toString();
    }

    private void appendMethod(StringBuilder sb, MethodConfigView m, int index, int total) {
        String name = m.getMethodName();
        String client = m.getClientCode() == null ? ConfigKey.DEFAULT_CLIENT : m.getClientCode();
        String quotedName = quote(name);
        String quotedClient = quote(client);

        sb.append("-- [").append(index).append('/').append(total).append("] ")
          .append(client).append('.').append(name);
        if (m.getRemark() != null && !m.getRemark().trim().isEmpty()) {
            sb.append(" —— ").append(m.getRemark().trim());
        }
        sb.append('\n');
        if (m.getPackageName() != null && !m.getPackageName().isEmpty()) {
            sb.append("-- 调用: ")
              .append(m.getSchemaName() == null ? "" : m.getSchemaName() + ".")
              .append(m.getPackageName()).append('.').append(m.getProcedureName())
              .append('（').append(m.getBindMode()).append(" / ").append(m.getResultMode())
              .append(" / ").append(m.getTransactionMode()).append("）\n");
        }

        sb.append("MERGE INTO SP_METHOD_CONFIG t\n");
        sb.append("USING (SELECT ").append(quotedClient).append(" AS CLIENT_CODE, ")
          .append(quotedName).append(" AS METHOD_NAME FROM DUAL) s\n");
        sb.append("ON (t.CLIENT_CODE = s.CLIENT_CODE AND t.METHOD_NAME = s.METHOD_NAME)\n");
        sb.append("WHEN MATCHED THEN UPDATE SET\n");
        sb.append("    SCHEMA_NAME = ").append(quote(m.getSchemaName())).append(",\n");
        sb.append("    PACKAGE_NAME = ").append(quote(m.getPackageName())).append(",\n");
        sb.append("    PROCEDURE_NAME = ").append(quote(m.getProcedureName())).append(",\n");
        sb.append("    BIND_MODE = ").append(quote(m.getBindMode())).append(",\n");
        sb.append("    RESULT_MODE = ").append(quote(m.getResultMode())).append(",\n");
        sb.append("    TRANSACTION_MODE = ").append(quote(m.getTransactionMode())).append(",\n");
        sb.append("    ENABLED = ").append(quote(m.isEnabled() ? "Y" : "N")).append(",\n");
        sb.append("    REMARK = ").append(quote(m.getRemark())).append('\n');
        sb.append("WHEN NOT MATCHED THEN INSERT\n");
        sb.append("    (").append(METHOD_COLUMNS).append(")\n");
        sb.append("VALUES\n");
        sb.append("    (").append(quotedClient).append(", ").append(quotedName)
          .append(", ").append(quote(m.getSchemaName()))
          .append(", ").append(quote(m.getPackageName()))
          .append(", ").append(quote(m.getProcedureName()))
          .append(", ").append(quote(m.getBindMode()))
          .append(", ").append(quote(m.getResultMode()))
          .append(", ").append(quote(m.getTransactionMode()))
          .append(", ").append(quote(m.isEnabled() ? "Y" : "N"))
          .append(", ").append(quote(m.getRemark()))
          .append(");\n\n");

        sb.append("DELETE FROM SP_PARAM_DEF WHERE CLIENT_CODE = ").append(quotedClient)
          .append(" AND METHOD_NAME = ").append(quotedName).append(";\n");
        List<ParamDefView> params = m.getParams();
        if (params != null && !params.isEmpty()) {
            for (ParamDefView p : params) {
                sb.append("INSERT INTO SP_PARAM_DEF ").append(PARAM_COLUMNS).append(" VALUES (")
                  .append(quotedClient)
                  .append(", ").append(quotedName)
                  .append(", ").append(quote(p.getParamName()))
                  .append(", ").append(quote(p.getApiName()))
                  .append(", ").append(quote(p.getParamDirection()))
                  .append(", ").append(quote(p.getSqlType()))
                  .append(", ").append(quote(p.getApiType()))
                  .append(", ").append(p.getPosition() == null ? "NULL" : String.valueOf(p.getPosition()))
                  .append(", ").append(quote(p.isRequired() ? "Y" : "N"))
                  .append(");\n");
            }
        } else {
            sb.append("-- 无参数定义（METADATA 模式下由驱动自动发现）\n");
        }
        sb.append('\n');
    }

    /** Oracle 字符串字面量：单引号加倍，NULL 显式写出。 */
    private String quote(String value) {
        if (value == null) {
            return "NULL";
        }
        return "'" + value.replace("'", "''") + "'";
    }
}
