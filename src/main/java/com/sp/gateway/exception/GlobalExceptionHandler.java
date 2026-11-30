package com.sp.gateway.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.sp.gateway.plan.ConfigResolutionException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常处理器，按照设计文档 §7 统一异常响应格式。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(SpExecutionException.class)
    public ResponseEntity<Map<String, Object>> handleSpExecution(SpExecutionException ex) {
        log.error("SP execution error: {}", ex.getMessage(), ex);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "SP_EXECUTION_ERROR");
        body.put("method", ex.getMethodName());

        String schema = ex.getSchemaName();
        String proc;
        if (schema != null && ex.getPackageName() != null) {
            proc = schema + "." + ex.getPackageName() + "." + ex.getProcedureName();
        } else if (ex.getPackageName() != null) {
            proc = ex.getPackageName() + "." + ex.getProcedureName();
        } else if (schema != null) {
            proc = schema + "." + ex.getProcedureName();
        } else {
            proc = ex.getProcedureName();
        }
        body.put("procedure", proc);
        // schema 单独暴露，便于排查是否调到了错误 schema 下的同名过程
        body.put("schema", schema);
        body.put("oraCode", ex.getOraCode());
        body.put("message", ex.getOraMessage());
        // 常见 ORA 错误提示，辅助快速定位
        body.put("hint", hintFor(ex.getOraCode()));
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }

    /** 根据 ORA 错误码给出排查提示。 */
    private String hintFor(Integer oraCode) {
        if (oraCode == null) return null;
        switch (oraCode) {
            case 1722: // ORA-01722 无效数字
                return "ORA-01722 无效数字。常见原因有两种："
                     + "1) 请求参数或 SP_PARAM_DEF 中声明为 NUMBER 的参数收到了非数字值；"
                     + "2) 存储过程内部存在隐式类型转换（例如 VARCHAR2 列与 NUMBER 变量比较），"
                     + "这类错误通常在游标 FETCH 阶段才抛出，过程的 WHEN OTHERS 捕获不到。"
                     + "请优先核对过程 SQL 中的比较条件与真实列类型，再检查 SP_PARAM_DEF 的参数顺序/类型。";
            case 6550:  // ORA-06550
            case 904:   // ORA-00904
                return "过程或包不存在/未编译。请确认 SCHEMA_NAME/PACKAGE_NAME/PROCEDURE_NAME 正确，"
                     + "且过程在目标 schema 下有效。";
            case 1008:  // ORA-01008
                return "参数未全部绑定。请检查请求 params 的键名是否与 SP_PARAM_DEF.API_NAME（对外名，留空即 PARAM_NAME）一致。"
                     + "若刚改过配置表，请先调用 POST /actuator/sp-refresh/{methodName} 刷新缓存。";
            case 1013:  // ORA-01013
                return "语句被取消，通常是存储过程执行超时（sp-gateway.query-timeout-seconds / "
                     + "sp-gateway.method-query-timeouts）。请优化过程或调整该方法允许的超时时间。";
            default:
                return null;
        }
    }

    /** P1-2：调用方身份校验失败。不区分"方法不存在"与"无权访问"，避免越权探测。 */
    @ExceptionHandler(ClientAuthException.class)
    public ResponseEntity<Map<String, Object>> handleClientAuth(ClientAuthException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "CLIENT_NOT_AUTHORIZED");
        body.put("message", "调用方未通过身份校验");
        body.put("reason", ex.getReason());
        body.put("hint", "请确认请求头 X-Client-Code 是否在允许范围内，"
                + "以及在 client-auth-mode=secret 时 X-Client-Secret 是否与配置一致。");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
    }

    @ExceptionHandler(SpProcedureReportedException.class)
    public ResponseEntity<Map<String, Object>> handleReported(SpProcedureReportedException ex) {
        log.warn("SP reported failure: {}", ex.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "SP_PROCEDURE_ERROR");
        body.put("method", ex.getMethodName());
        String schema = ex.getSchemaName();
        String proc;
        if (schema != null && ex.getPackageName() != null) {
            proc = schema + "." + ex.getPackageName() + "." + ex.getProcedureName();
        } else if (ex.getPackageName() != null) {
            proc = ex.getPackageName() + "." + ex.getProcedureName();
        } else if (schema != null) {
            proc = schema + "." + ex.getProcedureName();
        } else {
            proc = ex.getProcedureName();
        }
        body.put("procedure", proc);
        body.put("schema", schema);
        // 过程回填的原始错误码（可能是 -1745 这类负数），同时给出便于对照 ORA 文档的正数
        body.put("reportedCode", ex.getReportedCode());
        body.put("oraCode", ex.getOraCode());
        body.put("message", ex.getReportedMessage());
        body.put("hint", "存储过程已正常返回，但通过 OUT 参数回填了错误码。"
                + "这类失败不会抛 JDBC 异常，需按 ORA 错误码排查过程内部逻辑。");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }

    @ExceptionHandler(ConfigConflictException.class)
    public ResponseEntity<Map<String, Object>> handleConflict(ConfigConflictException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "CONFIG_CONFLICT");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @ExceptionHandler(ConfigNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(ConfigNotFoundException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "CONFIG_NOT_FOUND");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    /** 配置缺失 / 已停用：属于调用方可见的配置问题，不应报 500。 */
    @ExceptionHandler(ConfigResolutionException.class)
    public ResponseEntity<Map<String, Object>> handleConfigResolution(ConfigResolutionException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        boolean disabled = msg.startsWith("Method not enabled");
        body.put("code", disabled ? "METHOD_DISABLED" : "METHOD_NOT_FOUND");
        body.put("message", msg);
        if (disabled) {
            body.put("hint", "该方法当前为停用状态。请确认调用方编码是否正确，或联系配置管理员启用。");
        } else {
            body.put("hint", "未找到匹配的配置。请检查 methodName，以及请求头 X-Client-Code 是否与配置的调用方一致。");
        }
        return ResponseEntity.status(disabled ? HttpStatus.FORBIDDEN : HttpStatus.NOT_FOUND).body(body);
    }

    /**
     * 参数与执行计划不匹配。
     *
     * 单独处理只为附加一条 hint：改过配置表却忘记刷新缓存时，网关仍持有旧计划，
     * 表现为"库里配了 patientId，调用却报缺 P_PATIENT_ID"。这类问题单看报错很难
     * 联想到缓存，因此显式提示。状态码仍是 400（请求问题，不是服务故障）。
     */
    @ExceptionHandler(ParamBindingException.class)
    public ResponseEntity<Map<String, Object>> handleParamBinding(ParamBindingException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "BAD_REQUEST");
        body.put("message", ex.getMessage());
        body.put("hint", ParamBindingException.HINT);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "BAD_REQUEST");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Spring MVC 层的常见请求错误必须在通用 Exception 处理器之前区分出来，
     * 否则非法 JSON、缺参数、方法不支持等都会被打包成 500，误导调用方排查方向。
     */
    @ExceptionHandler({HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MissingPathVariableException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "BAD_REQUEST");
        body.put("message", badRequestMessage(ex));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    private String badRequestMessage(Exception ex) {
        if (ex instanceof HttpMessageNotReadableException) {
            return "请求体不是合法的 JSON，或字段类型不匹配";
        }
        return ex.getMessage();
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "METHOD_NOT_ALLOWED");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(body);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "UNSUPPORTED_MEDIA_TYPE");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).body(body);
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Map<String, Object>> handleMediaTypeNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "NOT_ACCEPTABLE");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).body(body);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneral(Exception ex) {
        log.error("Unexpected error", ex);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "INTERNAL_ERROR");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }
}
