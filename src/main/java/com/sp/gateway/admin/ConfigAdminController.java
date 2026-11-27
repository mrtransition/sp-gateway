package com.sp.gateway.admin;

import com.sp.gateway.admin.dto.ApiResponse;
import com.sp.gateway.admin.dto.CopyRequest;
import com.sp.gateway.admin.dto.MethodConfigRequest;
import com.sp.gateway.admin.dto.MethodConfigView;
import com.sp.gateway.admin.dto.MethodSummary;
import com.sp.gateway.admin.dto.PageResult;
import com.sp.gateway.admin.dto.ParamDefRequest;
import com.sp.gateway.admin.dto.ParamDefView;
import com.sp.gateway.admin.dto.ToggleRequest;
import com.sp.gateway.admin.service.ConfigSqlExporter;
import com.sp.gateway.admin.service.MethodConfigService;
import com.sp.gateway.metadata.OracleMetadataService;
import com.sp.gateway.plan.ConfigKey;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置台 REST 接口：SP_METHOD_CONFIG / SP_PARAM_DEF 的可视化增删改查。
 *
 * 约定：
 * - 所有响应统一包一层 {code, message, data}；
 * - 保存接口接收的是「完整方法 + 完整参数列表」，服务层整体替换参数，避免前端做增量同步；
 * - 写操作成功后服务层已清理网关缓存，前端不需要再单独刷新。
 */
@RestController
@RequestMapping("/api/admin/config")
public class ConfigAdminController {

    private final MethodConfigService configService;
    private final ConfigSqlExporter sqlExporter;
    private final OracleMetadataService metadataService;

    public ConfigAdminController(MethodConfigService configService,
                                 ConfigSqlExporter sqlExporter,
                                 OracleMetadataService metadataService) {
        this.configService = configService;
        this.sqlExporter = sqlExporter;
        this.metadataService = metadataService;
    }

    // ------------------------------------------------------------------
    // 列表与详情
    // ------------------------------------------------------------------

    @GetMapping("/methods")
    public ApiResponse<PageResult<MethodSummary>> list(
            @RequestParam(required = false) String clientCode,
            @RequestParam(required = false) Boolean effective,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (effective != null && effective) {
            return ApiResponse.ok(configService.listEffective(clientCode, keyword, enabled, page, size));
        }
        return ApiResponse.ok(configService.list(clientCode, keyword, enabled, page, size));
    }

    /** 已配置的调用方列表（管理台筛选下拉）。 */
    @GetMapping("/clients")
    public ApiResponse<List<String>> clients() {
        return ApiResponse.ok(configService.listClients());
    }

    @GetMapping("/methods/{methodName}")
    public ApiResponse<MethodConfigView> get(@PathVariable String methodName,
                                             @RequestParam(required = false) String clientCode) {
        return ApiResponse.ok(configService.get(clientCode, methodName));
    }

    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats(@RequestParam(required = false) String clientCode) {
        return ApiResponse.ok(configService.stats(clientCode));
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    @PostMapping("/methods")
    public ApiResponse<MethodConfigView> create(@RequestBody MethodConfigRequest request) {
        if (request != null) {
            request.setOriginalMethodName(null);
            request.setOriginalClientCode(null);
        }
        return ApiResponse.ok("已创建", configService.save(request));
    }

    @PutMapping("/methods/{methodName}")
    public ApiResponse<MethodConfigView> update(@PathVariable String methodName,
                                                @RequestParam(required = false) String clientCode,
                                                @RequestBody MethodConfigRequest request) {
        if (request != null) {
            if (request.getOriginalMethodName() == null) {
                request.setOriginalMethodName(methodName);
            }
            if (request.getOriginalClientCode() == null) {
                request.setOriginalClientCode(clientCode);
            }
        }
        return ApiResponse.ok("已保存", configService.save(request));
    }

    @DeleteMapping("/methods/{methodName}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable String methodName,
                                                   @RequestParam(required = false) String clientCode) {
        configService.delete(clientCode, methodName);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("clientCode", ConfigKey.normalizeClient(clientCode));
        data.put("methodName", methodName);
        data.put("deleted", true);
        return ApiResponse.ok("已删除", data);
    }

    @PostMapping("/methods/{methodName}/toggle")
    public ApiResponse<MethodConfigView> toggle(@PathVariable String methodName,
                                                @RequestParam(required = false) String clientCode,
                                                @RequestBody ToggleRequest request) {
        boolean enabled = request == null || request.getEnabled() == null
                ? true : request.getEnabled();
        return ApiResponse.ok(configService.toggle(clientCode, methodName, enabled));
    }

    @PostMapping("/methods/{methodName}/copy")
    public ApiResponse<MethodConfigView> copy(@PathVariable String methodName,
                                              @RequestParam(required = false) String clientCode,
                                              @RequestBody CopyRequest request) {
        return ApiResponse.ok("已复制", configService.copy(clientCode, methodName, request));
    }

    @PostMapping("/methods/{methodName}/refresh")
    public ApiResponse<Map<String, Object>> refresh(@PathVariable String methodName) {
        configService.refresh(methodName);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("refreshed", methodName);
        return ApiResponse.ok("缓存已刷新", data);
    }

    @PostMapping("/refresh-all")
    public ApiResponse<Map<String, Object>> refreshAll() {
        configService.refreshAll();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("refreshed", "ALL");
        return ApiResponse.ok("全部缓存已刷新", data);
    }

    // ------------------------------------------------------------------
    // 元数据辅助：从 Oracle 字典直接生成参数草稿
    // ------------------------------------------------------------------

    @GetMapping("/owners")
    public ApiResponse<List<String>> owners() {
        return ApiResponse.ok(metadataService.listOwners());
    }

    @GetMapping("/packages")
    public ApiResponse<List<String>> packages(@RequestParam String owner) {
        return ApiResponse.ok(metadataService.listPackages(owner.toUpperCase()));
    }

    @GetMapping("/procedures")
    public ApiResponse<List<String>> procedures(@RequestParam String owner,
                                                @RequestParam(required = false) String packageName) {
        return ApiResponse.ok(metadataService.listProcedures(
                owner.toUpperCase(),
                packageName == null ? null : packageName.toUpperCase()));
    }

    @GetMapping("/draft-params")
    public ApiResponse<Map<String, Object>> draftParams(@RequestParam String owner,
                                                        @RequestParam(required = false) String packageName,
                                                        @RequestParam String procedure) {
        String o = owner.toUpperCase();
        String pkg = packageName == null || packageName.trim().isEmpty()
                ? null : packageName.toUpperCase();
        String proc = procedure.toUpperCase();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("owner", o);
        data.put("package", pkg);
        data.put("procedure", proc);
        data.put("draft", metadataService.generateParamDraft(o, pkg, proc));
        return ApiResponse.ok(data);
    }

    // ------------------------------------------------------------------
    // SQL 导出
    // ------------------------------------------------------------------

    /**
     * 保存前预览：把前端正在编辑的表单（尚未落库）转换成将写入的 SQL。
     * 与导出共用 ConfigSqlExporter，避免预览与实际脚本不一致。
     */
    @PostMapping(value = "/preview-sql", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> previewSql(@RequestBody MethodConfigRequest request) {
        MethodConfigView view = new MethodConfigView();
        view.setClientCode(request == null ? ConfigKey.DEFAULT_CLIENT
                : ConfigKey.normalizeClient(request.getClientCode()));
        view.setMethodName(request == null ? null : request.getMethodName());
        view.setSchemaName(request == null ? null : request.getSchemaName());
        view.setPackageName(request == null ? null : request.getPackageName());
        view.setProcedureName(request == null ? null : request.getProcedureName());
        view.setBindMode(request == null || request.getBindMode() == null ? "METADATA" : request.getBindMode());
        view.setResultMode(request == null || request.getResultMode() == null ? "CURSOR" : request.getResultMode());
        view.setTransactionMode(request == null || request.getTransactionMode() == null ? "NONE" : request.getTransactionMode());
        view.setEnabled(request == null || request.getEnabled() == null || request.getEnabled());
        view.setRemark(request == null ? null : request.getRemark());

        List<ParamDefView> params = new ArrayList<>();
        if (request != null && request.getParams() != null) {
            int index = 0;
            for (ParamDefRequest p : request.getParams()) {
                index++;
                if (p == null) {
                    continue;
                }
                ParamDefView pv = new ParamDefView();
                pv.setParamName(p.getParamName());
                pv.setParamDirection(p.getParamDirection() == null ? "IN" : p.getParamDirection().toUpperCase());
                pv.setSqlType(p.getSqlType());
                pv.setPosition(p.getPosition() == null ? index : p.getPosition());
                pv.setRequired(p.getRequired() == null
                        ? !"OUT".equalsIgnoreCase(pv.getParamDirection())
                        : p.getRequired());
                params.add(pv);
            }
        }
        view.setParams(params);
        view.setParamCount(params.size());

        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .body(sqlExporter.export(view));
    }


    @GetMapping(value = "/export-sql", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> exportSql(@RequestParam(required = false) List<String> methodName,
                                            @RequestParam(required = false) String clientCode) {
        String sql;
        String fileName;
        if (methodName == null || methodName.isEmpty()) {
            List<MethodConfigView> all = configService.listAll();
            sql = sqlExporter.export(all);
            fileName = "sp-config-all.sql";
        } else if (methodName.size() == 1) {
            sql = sqlExporter.export(configService.get(clientCode, methodName.get(0)));
            fileName = "sp-config-" + sanitize(methodName.get(0)) + ".sql";
        } else {
            List<MethodConfigView> selected = new ArrayList<>();
            for (String name : methodName) {
                selected.add(configService.get(clientCode, name));
            }
            sql = sqlExporter.export(selected);
            fileName = "sp-config-" + selected.size() + "-methods.sql";
        }

        byte[] body = sql.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .contentLength(body.length)
                .body(sql);
    }

    private String sanitize(String name) {
        return name.replaceAll("[^A-Za-z0-9_.-]", "_");
    }
}
