package com.example.gis.service;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.dto.ExportReq;
import com.example.gis.dto.StatDto;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * API-07 导出（SPEC/03-api-contract.md §9）。
 *
 * <p>五条硬规则：
 * <ol>
 *   <li>UTF-8；csv 必须带 BOM（{@code EF BB BF}），xlsx 是 zip 容器，不加 BOM
 *       （docs/接口约定.md §9 ②）；</li>
 *   <li>文件名时间戳为服务器当前时间，14 位 {@code yyyyMMddHHmmss}；</li>
 *   <li>表头为中文，指标列名与界面逐字一致；</li>
 *   <li>导出内容严格按 {@code params} 取数，MUST NOT 忽略筛选导全量；</li>
 *   <li>0 行也必须产文件（只有表头），由调用方回 {@code X-Row-Count: 0}。</li>
 * </ol>
 *
 * <p>xlsx 由本类内置的最小 OOXML 写出器生成，**不引入 POI**：
 * 导出只需要"一张表 + 纯文本/数字单元格"，Apache POI 会带来 10 MB 级依赖与
 * CVE 维护面，而本项目 pom 由 R6 维护，改动成本高于收益。
 * 生成物为 ECMA-376 最小包（Content_Types + 三层 rels + workbook + worksheet + styles），
 * Excel / WPS / LibreOffice 均可直接打开。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExportService {

    static final String TYPE_STAT_DISTRICT = "STAT_DISTRICT";
    static final String TYPE_COVERAGE = "COVERAGE";
    static final String TYPE_ANALYSIS = "ANALYSIS";

    static final String FORMAT_XLSX = "xlsx";
    static final String FORMAT_CSV = "csv";

    static final String CONTENT_TYPE_XLSX =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final String CONTENT_TYPE_CSV = "text/csv; charset=utf-8";

    /** BOM：Excel 打开 UTF-8 CSV 不乱码的唯一保障。 */
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final int MAX_FILENAME = 50;
    private static final String DEFAULT_FILENAME = "export";
    /** Windows/Linux 文件名非法字符（契约禁止事项 2）。 */
    private static final String ILLEGAL_FILENAME_CHARS = "[\\\\/:*?\"<>|\\r\\n\\t]";

    private static final Set<String> TYPES = Set.of(TYPE_STAT_DISTRICT, TYPE_COVERAGE, TYPE_ANALYSIS);
    private static final Set<String> FORMATS = Set.of(FORMAT_XLSX, FORMAT_CSV);

    private final StatsService statsService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    /**
     * 一次导出的结果。{@code content} 已是最终字节（csv 含 BOM），控制器直接写响应体。
     */
    public record ExportFile(byte[] content, String contentType, String filename, int rowCount) {
    }

    public ExportFile export(ExportReq req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        String type = trimToNull(req.getType());
        if (type == null || !TYPES.contains(type)) {
            // 契约 §9 错误表：type 非枚举 → 1001（以 JSON 包装返回）
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        String format = trimToNull(req.getFormat());
        if (format == null) {
            format = FORMAT_XLSX;
        }
        format = format.toLowerCase(Locale.ROOT);
        if (!FORMATS.contains(format)) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }

        Map<String, Object> params = req.getParams() == null ? Map.of() : req.getParams();
        Table table = switch (type) {
            case TYPE_STAT_DISTRICT -> statDistrictTable(params);
            case TYPE_COVERAGE -> coverageTable(params);
            case TYPE_ANALYSIS -> analysisTable(params);
            default -> throw new BizException(ErrorCode.INVALID_PARAM);
        };

        byte[] content;
        try {
            content = FORMAT_CSV.equals(format)
                    ? toCsv(table)
                    : XlsxWriter.write(table.headers, table.rows, "数据");
        } catch (IOException | RuntimeException e) {
            log.error("导出文件生成失败 type={} format={}", type, format, e);
            throw new BizException(ErrorCode.SYSTEM_ERROR);
        }

        String filename = buildFilename(req.getFilename(), format);
        int rowCount = table.rows.size();
        audit(type, format, params, filename, rowCount);
        log.info("导出完成 type={} format={} rows={} filename={}", type, format, rowCount, filename);
        return new ExportFile(content,
                FORMAT_CSV.equals(format) ? CONTENT_TYPE_CSV : CONTENT_TYPE_XLSX,
                filename, rowCount);
    }

    // ---------------------------------------------------------------- 取数

    /** 表头 + 数据行；单元格允许 String / Number / null。 */
    record Table(List<String> headers, List<List<Object>> rows) {
    }

    /**
     * 分区统计：直接复用 API-04 的查询，保证"导出所见 = 界面所见"，
     * 也保证版本选择、null 语义（分母为 0）与接口完全一致。
     */
    private Table statDistrictTable(Map<String, Object> params) {
        String level = str(params.get("level"));
        if (level == null) {
            // level 是 API-04 的必填项，缺省无法定位数据集
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        String categoryL1 = str(params.get("categoryL1"));
        String metric = str(params.get("metric"));
        String districtCode = str(params.get("districtCode"));

        StatDto stat;
        try {
            stat = statsService.query(level, categoryL1, metric, districtCode);
        } catch (BizException e) {
            // 统计无数据时导出空表（只有表头）而不是报错：契约 §9 规则 5 只认行数为 0
            if (e.getErrorCode() == ErrorCode.NOT_FOUND) {
                List<String> headers = statHeaders(metric == null ? "count" : metric);
                return new Table(headers, List.of());
            }
            throw e;
        }

        List<String> headers = statHeaders(stat.getMetric());
        boolean withFacCount = !"count".equals(stat.getMetric());
        List<List<Object>> rows = new ArrayList<>(stat.getList().size());
        for (StatDto.Item item : stat.getList()) {
            List<Object> row = new ArrayList<>(headers.size());
            row.add(item.getUnitCode());
            row.add(item.getUnitName());
            row.add(plain(item.getValue()));
            row.add(stat.getUnit());
            if (withFacCount) {
                row.add(item.getFacCount());
            }
            row.add(item.getPopTotal());
            row.add(stat.getDataDate());
            rows.add(row);
        }
        return new Table(headers, rows);
    }

    /**
     * 表头：指标列名与界面逐字一致（frontend/src/modules/report/districtTable.js），
     * 另外补 {@code 单元代码}（对账用）与 {@code 数据版本}（口径用）。
     *
     * <p>指标为 {@code count} 时不再重复给「设施数」列——指标列本身就是设施数，
     * 两列同名会让 Excel 里出现两个「设施数」，前端透视时无法区分。
     */
    static List<String> statHeaders(String metric) {
        String metricLabel = switch (metric) {
            case "density" -> "设施密度(个/km²)";
            case "perCapita" -> "每万人设施数";
            default -> "设施数";
        };
        List<String> headers = new ArrayList<>(7);
        headers.add("单元代码");
        headers.add("单元名称");
        headers.add(metricLabel);
        headers.add("单位");
        if (!"count".equals(metric)) {
            headers.add("设施数");
        }
        headers.add("常住人口");
        headers.add("数据版本");
        return headers;
    }

    /** 覆盖率：STAT_COVERAGE 预计算表，dataDate 缺省取最新版本。 */
    private Table coverageTable(Map<String, Object> params) {
        String categoryL2 = str(params.get("categoryL2"));
        Integer thresholdMin = intOrNull(params.get("thresholdMin"));
        String dataDate = str(params.get("dataDate"));

        String date = dataDate != null ? dataDate : jdbc.queryForObject(
                "SELECT DATE_FORMAT(MAX(DATA_DATE), '%Y-%m-%d') FROM STAT_COVERAGE", String.class);
        List<String> headers = List.of("街道代码", "街道名称", "设施中类",
                "判定阈值(分钟)", "覆盖率", "是否达标", "未覆盖小区数", "数据版本");
        if (date == null) {
            return new Table(headers, List.of());
        }

        StringBuilder sql = new StringBuilder("""
                SELECT UNIT_CODE, UNIT_NAME, CAT_L2, THRESHOLD_MIN, COVERAGE_RATE,
                       QUALIFIED, GAP_COUNT, DATE_FORMAT(DATA_DATE, '%Y-%m-%d')
                  FROM STAT_COVERAGE
                 WHERE DATA_DATE = ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(date);
        if (categoryL2 != null) {
            sql.append(" AND CAT_L2 = ?");
            args.add(categoryL2);
        }
        if (thresholdMin != null) {
            sql.append(" AND THRESHOLD_MIN = ?");
            args.add(thresholdMin);
        }
        sql.append(" ORDER BY UNIT_CODE ASC, CAT_L2 ASC, THRESHOLD_MIN ASC");

        List<List<Object>> rows = new ArrayList<>();
        jdbc.query(sql.toString(), rs -> {
            rows.add(Arrays.asList(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getInt(4),
                    plain(rs.getBigDecimal(5)),
                    rs.getInt(6) == 1 ? "达标" : "未达标",
                    rs.getInt(7),
                    rs.getString(8)));
        }, args.toArray());
        return new Table(headers, rows);
    }

    /** 可达性分析快照：taskId 必填，查不到按 0 行处理（契约规则 5）。 */
    private Table analysisTable(Map<String, Object> params) {
        String taskId = str(params.get("taskId"));
        if (taskId == null) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        List<String> headers = List.of("单元代码", "单元名称", "阈值", "经度", "纬度", "可达性分值", "分级");
        List<List<Object>> rows = new ArrayList<>();
        jdbc.query("""
                SELECT UNIT_CODE, UNIT_NAME, THRESHOLD, LON, LAT, SCORE, LEVEL
                  FROM ANALYSIS_RESULT
                 WHERE TASK_ID = ?
                 ORDER BY RESULT_ID ASC
                """, rs -> {
            rows.add(Arrays.asList(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getObject(3) == null ? null : rs.getInt(3),
                    plain(rs.getBigDecimal(4)),
                    plain(rs.getBigDecimal(5)),
                    plain(rs.getBigDecimal(6)),
                    rs.getObject(7) == null ? null : rs.getInt(7)));
        }, taskId);
        return new Table(headers, rows);
    }

    // ---------------------------------------------------------------- CSV

    /** UTF-8 + BOM；每格加引号、内部引号双写、行尾 CRLF（Excel 兼容性最好）。 */
    static byte[] toCsv(Table table) {
        StringBuilder sb = new StringBuilder(1024);
        appendCsvRow(sb, table.headers);
        for (List<Object> row : table.rows) {
            appendCsvRow(sb, row);
        }
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[UTF8_BOM.length + body.length];
        System.arraycopy(UTF8_BOM, 0, out, 0, UTF8_BOM.length);
        System.arraycopy(body, 0, out, UTF8_BOM.length, body.length);
        return out;
    }

    private static void appendCsvRow(StringBuilder sb, List<?> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(csvText(cells.get(i))).append('"');
        }
        sb.append("\r\n");
    }

    private static String csvText(Object value) {
        if (value == null) {
            return "";
        }
        String text = value instanceof BigDecimal bd ? plain(bd).toPlainString() : String.valueOf(value);
        return text.replace("\"", "\"\"");
    }

    // ---------------------------------------------------------------- 文件名与审计

    /**
     * {@code <prefix>_<yyyyMMddHHmmss>.<ext>}。
     * 前缀清洗规则：去掉非法字符、压缩空白、截到 50 字符；清洗后为空则回落 {@code export}。
     */
    static String buildFilename(String rawPrefix, String ext) {
        String prefix = rawPrefix == null ? "" : rawPrefix.trim();
        prefix = prefix.replaceAll(ILLEGAL_FILENAME_CHARS, "").replaceAll("\\s+", " ").trim();
        // 去掉结尾的点与空格（Windows 不允许，且会让扩展名粘连）
        prefix = prefix.replaceAll("[. ]+$", "");
        if (prefix.isEmpty()) {
            prefix = DEFAULT_FILENAME;
        }
        if (prefix.length() > MAX_FILENAME) {
            prefix = prefix.substring(0, MAX_FILENAME);
        }
        return prefix + "_" + LocalDateTime.now().format(TS) + "." + ext;
    }

    /** 写 EXPORT_LOG 是审计要求，但落库失败不得让用户拿不到文件。 */
    private void audit(String type, String format, Map<String, Object> params,
                       String filename, int rowCount) {
        try {
            jdbc.update("""
                    INSERT INTO EXPORT_LOG (EXPORT_TYPE, FORMAT, PARAMS_JSON, FILE_NAME, ROW_COUNT, CREATE_TIME)
                    VALUES (?, ?, ?, ?, ?, NOW())
                    """, type, format, toJson(params), truncate(filename, 200), rowCount);
        } catch (RuntimeException e) {
            log.warn("导出日志写入失败 type={} filename={}", type, filename, e);
        }
    }

    private String toJson(Map<String, Object> params) {
        try {
            Map<String, Object> ordered = new LinkedHashMap<>(params);
            return objectMapper.writeValueAsString(ordered);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    // ---------------------------------------------------------------- 工具

    /** DECIMAL 去尾零，与 API-04 的数值口径保持一致（167.0000 → 167）。 */
    static BigDecimal plain(BigDecimal value) {
        if (value == null) {
            return null;
        }
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static Integer intOrNull(Object value) {
        String s = str(value);
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
    }

    private static String trimToNull(String value) {
        return str(value);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    // ================================================================ 最小 OOXML 写出器

    /**
     * 最小 xlsx 生成器（不依赖 POI）。
     *
     * <p>包结构：{@code [Content_Types].xml} + {@code _rels/.rels} + {@code xl/workbook.xml}
     * + {@code xl/_rels/workbook.xml.rels} + {@code xl/worksheets/sheet1.xml} + {@code xl/styles.xml}。
     * 字符串用 inlineStr 内联，数字用 {@code <v>}，首行加粗（styles.xml 的 cellXfs[1]）。
     *
     * <p>不做列宽自适应与自动筛选：契约未要求，而列宽算法对中文宽度的估算在不同
     * Excel 版本上不一致，反而会让"表头逐字一致"的验收更难判。
     */
    static final class XlsxWriter {

        private XlsxWriter() {
        }

        static byte[] write(List<String> headers, List<List<Object>> rows, String sheetName)
                throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
                put(zip, "[Content_Types].xml", contentTypes());
                put(zip, "_rels/.rels", rootRels());
                put(zip, "xl/workbook.xml", workbook(sheetName));
                put(zip, "xl/_rels/workbook.xml.rels", workbookRels());
                put(zip, "xl/styles.xml", styles());
                put(zip, "xl/worksheets/sheet1.xml", sheet(headers, rows));
            }
            return out.toByteArray();
        }

        private static void put(ZipOutputStream zip, String name, String xml) throws IOException {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(xml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        private static String contentTypes() {
            return """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">\
                    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>\
                    <Default Extension="xml" ContentType="application/xml"/>\
                    <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>\
                    <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>\
                    <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>\
                    </Types>""";
        }

        private static String rootRels() {
            return """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">\
                    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>\
                    </Relationships>""";
        }

        private static String workbook(String sheetName) {
            return """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" \
                    xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">\
                    <sheets><sheet name="%s" sheetId="1" r:id="rId1"/></sheets>\
                    </workbook>""".formatted(escape(sheetName == null ? "数据" : sheetName));
        }

        private static String workbookRels() {
            return """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">\
                    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>\
                    <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>\
                    </Relationships>""";
        }

        /** 两套字体：0 常规、1 加粗；cellXfs 与之一一对应。 */
        private static String styles() {
            return """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">\
                    <fonts count="2"><font><sz val="11"/><name val="宋体"/></font>\
                    <font><b/><sz val="11"/><name val="宋体"/></font></fonts>\
                    <fills count="2"><fill><patternFill patternType="none"/></fill>\
                    <fill><patternFill patternType="gray125"/></fill></fills>\
                    <borders count="1"><border/></borders>\
                    <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>\
                    <cellXfs count="2">\
                    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>\
                    <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>\
                    </cellXfs>\
                    <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>\
                    </styleSheet>""";
        }

        private static String sheet(List<String> headers, List<List<Object>> rows) {
            StringBuilder sb = new StringBuilder(2048);
            sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
                    .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
                    .append("<sheetData>");

            appendRow(sb, 1, headers, true);
            int rowIndex = 2;
            for (List<Object> row : rows) {
                appendRow(sb, rowIndex++, row, false);
            }

            sb.append("</sheetData></worksheet>");
            return sb.toString();
        }

        private static void appendRow(StringBuilder sb, int rowIndex, List<?> cells, boolean bold) {
            sb.append("<row r=\"").append(rowIndex).append("\">");
            for (int c = 0; c < cells.size(); c++) {
                Object value = cells.get(c);
                if (value == null || (value instanceof String s && s.isEmpty())) {
                    continue;
                }
                String ref = columnName(c) + rowIndex;
                String style = bold ? " s=\"1\"" : "";
                if (value instanceof Number n) {
                    sb.append("<c r=\"").append(ref).append('"').append(style).append("><v>")
                            .append(numberText(n)).append("</v></c>");
                } else {
                    sb.append("<c r=\"").append(ref).append('"').append(style)
                            .append(" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                            .append(escape(String.valueOf(value))).append("</t></is></c>");
                }
            }
            sb.append("</row>");
        }

        private static String numberText(Number n) {
            if (n instanceof BigDecimal bd) {
                return plain(bd).toPlainString();
            }
            if (n instanceof Double || n instanceof Float) {
                double d = n.doubleValue();
                // 经纬度等小数按原样输出，避免 1.1E2 这种科学计数法
                return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            }
            return String.valueOf(n);
        }

        /** 0 → A，25 → Z，26 → AA。 */
        static String columnName(int index) {
            StringBuilder sb = new StringBuilder(2);
            int i = index;
            while (i >= 0) {
                sb.insert(0, (char) ('A' + i % 26));
                i = i / 26 - 1;
            }
            return sb.toString();
        }

        /** XML 实体转义；控制字符（除 \t \n \r）按 ECMA-376 不允许出现，直接丢弃。 */
        static String escape(String text) {
            StringBuilder sb = new StringBuilder(text.length() + 8);
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                switch (ch) {
                    case '&' -> sb.append("&amp;");
                    case '<' -> sb.append("&lt;");
                    case '>' -> sb.append("&gt;");
                    case '"' -> sb.append("&quot;");
                    case '\'' -> sb.append("&apos;");
                    default -> {
                        if (ch == '\t' || ch == '\n' || ch == '\r' || ch >= 0x20) {
                            sb.append(ch);
                        }
                    }
                }
            }
            return sb.toString();
        }
    }
}
