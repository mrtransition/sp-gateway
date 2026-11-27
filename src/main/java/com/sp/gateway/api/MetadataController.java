package com.sp.gateway.api;

import com.sp.gateway.metadata.OracleMetadataService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 元数据辅助端点：用于配置发布前的事实校验和草稿生成。
 * GET /api/metadata/args?owner=&packageName=&procedure=
 * packageName 可省略：不传时按独立过程查询（ALL_ARGUMENTS.PACKAGE_NAME IS NULL）。
 */
@RestController
@RequestMapping("/api/metadata")
public class MetadataController {

    private final OracleMetadataService metadataService;

    public MetadataController(OracleMetadataService metadataService) {
        this.metadataService = metadataService;
    }

    @GetMapping(value = "/args", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> args(@RequestParam String owner,
                                    @RequestParam(required = false) String packageName,
                                    @RequestParam String procedure) {
        String o = owner.trim().toUpperCase(Locale.ROOT);
        String pkg = trimToNull(packageName);
        if (pkg != null) {
            pkg = pkg.toUpperCase(Locale.ROOT);
        }
        String proc = procedure.trim().toUpperCase(Locale.ROOT);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("owner", o);
        resp.put("package", pkg);
        resp.put("procedure", proc);
        resp.put("arguments", metadataService.queryArgs(o, pkg, proc));
        resp.put("paramDraft", metadataService.generateParamDraft(o, pkg, proc));
        return resp;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        return v.isEmpty() ? null : v;
    }
}
