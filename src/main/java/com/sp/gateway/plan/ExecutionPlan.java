package com.sp.gateway.plan;

import java.util.Collections;
import java.util.List;

/**
 * 执行计划（Java 8 兼容，不使用 record）。
 * 配置表的只读快照，变更频率低。
 */
public class ExecutionPlan {

    /** 请求方声明的调用方编码（可能回退到 '*'）。 */
    private final String clientCode;
    /** 实际命中配置行的 CLIENT_CODE。 */
    private final String resolvedClientCode;
    private final String methodName;
    private final String schemaName;
    private final String packageName;
    private final String procedureName;
    private final BindMode bindMode;
    private final ResultMode resultMode;
    private final TransactionMode transactionMode;
    private final List<ParamDefinition> params;
    /** 是否回退到了公共默认配置。 */
    private final boolean fallbackToDefault;

    public ExecutionPlan(String clientCode, String resolvedClientCode, String methodName,
                         String schemaName, String packageName,
                         String procedureName, BindMode bindMode, ResultMode resultMode,
                         TransactionMode transactionMode, List<ParamDefinition> params,
                         boolean fallbackToDefault) {
        this.clientCode = clientCode;
        this.resolvedClientCode = resolvedClientCode;
        this.fallbackToDefault = fallbackToDefault;
        this.methodName = methodName;
        this.schemaName = schemaName;
        this.packageName = packageName;
        this.procedureName = procedureName;
        this.bindMode = bindMode;
        this.resultMode = resultMode;
        this.transactionMode = transactionMode;
        this.params = Collections.unmodifiableList(params);
    }

    public String getClientCode() { return clientCode; }
    public String getResolvedClientCode() { return resolvedClientCode; }
    public boolean isFallbackToDefault() { return fallbackToDefault; }
    public String getMethodName() { return methodName; }
    public String getSchemaName() { return schemaName; }
    public String getPackageName() { return packageName; }
    public String getProcedureName() { return procedureName; }
    public BindMode getBindMode() { return bindMode; }
    public ResultMode getResultMode() { return resultMode; }
    public TransactionMode getTransactionMode() { return transactionMode; }
    public List<ParamDefinition> getParams() { return params; }

    @Override
    public String toString() {
        return "ExecutionPlan{client='" + clientCode + "', resolved='" + resolvedClientCode +
               "', fallback=" + fallbackToDefault +
               ", methodName='" + methodName + "', schema='" + schemaName +
               "', package='" + packageName + "', procedure='" + procedureName +
               "', bindMode=" + bindMode + ", resultMode=" + resultMode +
               ", txMode=" + transactionMode + ", params=" + params.size() + "}";
    }
}
