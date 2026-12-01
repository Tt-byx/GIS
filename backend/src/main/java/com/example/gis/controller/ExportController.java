package com.example.gis.controller;

import com.example.gis.dto.ExportReq;
import com.example.gis.service.ExportService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * API-07 导出（SPEC/03-api-contract.md §9）。
 *
 * <p>成功返回**文件流，不套统一包装**；失败由 {@code GlobalExceptionHandler} 返回 JSON 包装
 * （{@code Content-Type: application/json}），前端 MUST 按 Content-Type 分支处理。
 *
 * <p>三个响应头一个都不能少：
 * <ul>
 *   <li>{@code Content-Type}：csv 为 {@code text/csv; charset=utf-8}；</li>
 *   <li>{@code Content-Disposition}：同时给 ASCII 回落名与 RFC 5987 的 {@code filename*}，
 *       中文文件名才不会在部分浏览器上变成乱码或直接截断；</li>
 *   <li>{@code X-Row-Count}：数据行数（不含表头），空结果必须显式回 {@code 0}。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ExportController {

    private static final String HEADER_ROW_COUNT = "X-Row-Count";

    private final ExportService exportService;

    @PostMapping("/export/excel")
    public ResponseEntity<byte[]> export(@RequestBody ExportReq req) {
        ExportService.ExportFile file = exportService.export(req);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentTypeHeader(file.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(file.filename()))
                .header(HEADER_ROW_COUNT, String.valueOf(file.rowCount()))
                .body(file.content());
    }

    /** 直接给出完整 Content-Type 串；经 MediaType 解析会把 charset 丢掉。 */
    private static String contentTypeHeader(String contentType) {
        return MediaType.parseMediaType(contentType).toString();
    }

    /** 14 位时间戳（契约 §9 业务规则 2）。 */
    private static final Pattern TIMESTAMP = Pattern.compile("(\\d{14})$");

    /**
     * {@code attachment; filename="<ascii 回落>"; filename*=UTF-8''<urlencoded>}。
     * 回落名只用 ASCII：HTTP 头按 ISO-8859-1 编码，中文字节会被浏览器按 latin1 解析成乱码。
     *
     * <p>前缀全是中文时不能把整段抹掉——时间戳要留住，否则同一目录连续导两次会互相覆盖。
     * 做法是把前缀与时间戳分开处理：中文前缀回落成 {@code export}，时间戳原样保留。
     */
    public static String contentDisposition(String filename) {
        int dot = filename.lastIndexOf('.');
        String ext = dot >= 0 ? filename.substring(dot) : "";
        String stem = dot >= 0 ? filename.substring(0, dot) : filename;

        // 先把 14 位时间戳摘出来，再看前缀还剩什么：只抹前缀，时间戳必须留住
        Matcher tsMatcher = TIMESTAMP.matcher(stem);
        String ts = tsMatcher.find() ? tsMatcher.group(1) : "";
        String prefixRaw = ts.isEmpty() ? stem : stem.substring(0, stem.length() - ts.length());

        // 去掉非 ASCII 字符而不是替换成 _，否则中文前缀会留下一长串下划线
        String asciiPrefix = sanitizeAscii(prefixRaw);
        if (asciiPrefix.replaceAll("[^A-Za-z0-9]", "").isEmpty()) {
            asciiPrefix = "export";
        }
        String ascii = asciiPrefix + (ts.isEmpty() ? "" : "_" + ts) + ext;

        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8)
                .replace("+", "%20");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    /** 只留 ASCII 的 {@code [A-Za-z0-9_.-]}，并去掉首尾分隔符，避免拼出 {@code a__b} 这种名字。 */
    private static String sanitizeAscii(String value) {
        return value.replaceAll("[^\\x20-\\x7E]", "")
                .replaceAll("[^A-Za-z0-9_.-]", "")
                .replaceAll("^[_.-]+", "")
                .replaceAll("[_.-]+$", "");
    }
}
