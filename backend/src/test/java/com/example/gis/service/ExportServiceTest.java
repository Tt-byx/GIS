package com.example.gis.service;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.controller.ExportController;
import com.example.gis.dto.ExportReq;
import com.example.gis.dto.StatDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * API-07 导出单元测试（T-030 DoD）。
 *
 * <p>断言的是"文件字节本身"：BOM、行尾、表头中文、zip 结构、文件名时间戳，
 * 而不是内部实现，因此换实现（例如以后真的引入 POI）不需要改这些用例。
 */
@DisplayName("API-07 导出")
class ExportServiceTest {

    private StatsService statsService;
    private ExportService exportService;

    @BeforeEach
    void setUp() {
        statsService = mock(StatsService.class);
        // JdbcTemplate 只用于写审计日志与查覆盖率，本组用例聚焦文件字节，故给空实现替身
        exportService = new ExportService(statsService, mock(org.springframework.jdbc.core.JdbcTemplate.class),
                new ObjectMapper());
    }

    private static ExportReq req(String type, String format, Map<String, Object> params) {
        ExportReq req = new ExportReq();
        req.setType(type);
        req.setFormat(format);
        req.setParams(params);
        return req;
    }

    private static StatDto statDto() {
        StatDto dto = new StatDto();
        dto.setLevel("street");
        dto.setMetric("count");
        dto.setUnit("个");
        dto.setDataDate("2026-11-05");

        StatDto.Item a = new StatDto.Item();
        a.setUnitCode("420107001");
        a.setUnitName("红钢城街道");
        a.setValue(new BigDecimal("43"));
        a.setPopTotal(186000);
        a.setFacCount(43);

        StatDto.Item b = new StatDto.Item();
        b.setUnitCode("420107002");
        b.setUnitName("新沟桥街道");
        b.setValue(null);
        b.setPopTotal(0);
        b.setFacCount(0);

        dto.setList(List.of(a, b));
        return dto;
    }

    // ---------------------------------------------------------------- CSV

    @Test
    @DisplayName("csv 前 3 字节为 EF BB BF、表头为中文、行尾 CRLF")
    void csvShouldHaveBomAndChineseHeader() {
        when(statsService.query(anyString(), any(), any(), any())).thenReturn(statDto());

        ExportService.ExportFile file = exportService.export(
                req("STAT_DISTRICT", "csv", Map.of("level", "street", "metric", "count")));

        byte[] bytes = file.content();
        assertThat(bytes[0] & 0xFF).isEqualTo(0xEF);
        assertThat(bytes[1] & 0xFF).isEqualTo(0xBB);
        assertThat(bytes[2] & 0xFF).isEqualTo(0xBF);

        String text = new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        assertThat(text).startsWith("\"单元代码\",\"单元名称\",\"设施数\",\"单位\",\"常住人口\",\"数据版本\"");
        assertThat(text).contains("\"红钢城街道\"");
        assertThat(text).contains("\r\n");
        assertThat(file.rowCount()).isEqualTo(2);
        assertThat(file.contentType()).isEqualTo(ExportService.CONTENT_TYPE_CSV);
    }

    @Test
    @DisplayName("0 行仍生成只有表头的文件，rowCount=0")
    void emptyResultShouldStillProduceHeaderOnlyFile() {
        when(statsService.query(anyString(), any(), any(), any())).thenReturn(statDto());
        ExportReq req = req("STAT_DISTRICT", "csv", Map.of("level", "street"));

        StatDto empty = new StatDto();
        empty.setLevel("street");
        empty.setMetric("density");
        empty.setUnit("个/km²");
        empty.setDataDate("2026-11-05");
        empty.setList(List.of());
        when(statsService.query(anyString(), any(), any(), any())).thenReturn(empty);

        ExportService.ExportFile file = exportService.export(req);

        assertThat(file.rowCount()).isZero();
        String text = new String(file.content(), 3, file.content().length - 3, StandardCharsets.UTF_8);
        assertThat(text.strip()).isEqualTo(
                "\"单元代码\",\"单元名称\",\"设施密度(个/km²)\",\"单位\",\"设施数\",\"常住人口\",\"数据版本\"");
    }

    @Test
    @DisplayName("统计无数据（2001）时导出空表而不是报错")
    void shouldFallbackToEmptyTableWhenStatsNotFound() {
        when(statsService.query(anyString(), any(), any(), any()))
                .thenThrow(new BizException(ErrorCode.NOT_FOUND));

        ExportService.ExportFile file = exportService.export(
                req("STAT_DISTRICT", "csv", Map.of("level", "district", "metric", "perCapita")));

        assertThat(file.rowCount()).isZero();
        String text = new String(file.content(), 3, file.content().length - 3, StandardCharsets.UTF_8);
        assertThat(text).contains("每万人设施数");
    }

    @Test
    @DisplayName("csv 中的引号、逗号按 RFC 4180 转义")
    void csvShouldEscapeQuotes() {
        StatDto dto = new StatDto();
        dto.setLevel("district");
        dto.setMetric("count");
        dto.setUnit("个");
        dto.setDataDate("2026-11-05");
        StatDto.Item item = new StatDto.Item();
        item.setUnitCode("420107");
        item.setUnitName("青山区\"东\"部,片区");
        item.setValue(new BigDecimal("1.50"));
        item.setPopTotal(1);
        item.setFacCount(1);
        dto.setList(List.of(item));
        when(statsService.query(anyString(), any(), any(), any())).thenReturn(dto);

        ExportService.ExportFile file = exportService.export(
                req("STAT_DISTRICT", "csv", Map.of("level", "district")));

        String text = new String(file.content(), 3, file.content().length - 3, StandardCharsets.UTF_8);
        assertThat(text).contains("\"青山区\"\"东\"\"部,片区\"");
        // DECIMAL 去尾零：1.50 → 1.5
        assertThat(text).contains("\"1.5\"");
    }

    // ---------------------------------------------------------------- XLSX

    @Test
    @DisplayName("xlsx 是 zip 容器且不含 BOM，包内含 sheet1 与中文表头")
    void xlsxShouldBeZipWithoutBom() throws IOException {
        when(statsService.query(anyString(), any(), any(), any())).thenReturn(statDto());

        ExportService.ExportFile file = exportService.export(
                req("STAT_DISTRICT", "xlsx", Map.of("level", "street")));

        byte[] bytes = file.content();
        assertThat(bytes[0] & 0xFF).isEqualTo(0x50); // 'P'
        assertThat(bytes[1] & 0xFF).isEqualTo(0x4B); // 'K'
        assertThat(file.contentType()).isEqualTo(ExportService.CONTENT_TYPE_XLSX);

        Map<String, String> entries = unzip(bytes);
        assertThat(entries).containsKeys("[Content_Types].xml", "_rels/.rels", "xl/workbook.xml",
                "xl/_rels/workbook.xml.rels", "xl/styles.xml", "xl/worksheets/sheet1.xml");
        assertThat(entries.get("xl/worksheets/sheet1.xml"))
                .contains("单元名称")
                .contains("<v>43</v>")
                .contains("<row r=\"3\">");
        // 第二行数值为 null，只写单元格引用不写 <v>，不能出现 NaN
        assertThat(entries.get("xl/worksheets/sheet1.xml")).doesNotContain("NaN").doesNotContain("null");
    }

    @Test
    @DisplayName("列名换算：0→A、25→Z、26→AA")
    void columnNameShouldHandleMoreThan26Columns() {
        assertThat(ExportService.XlsxWriter.columnName(0)).isEqualTo("A");
        assertThat(ExportService.XlsxWriter.columnName(25)).isEqualTo("Z");
        assertThat(ExportService.XlsxWriter.columnName(26)).isEqualTo("AA");
    }

    @Test
    @DisplayName("XML 实体与控制字符转义")
    void xlsxEscapeShouldEncodeXml() {
        assertThat(ExportService.XlsxWriter.escape("a<b&c\"d'e")).isEqualTo("a&lt;b&amp;c&quot;d&apos;e");
        assertThat(ExportService.XlsxWriter.escape("换\u0000行")).isEqualTo("换行");
    }

    // ---------------------------------------------------------------- 文件名与参数

    @Test
    @DisplayName("文件名带 14 位时间戳，非法字符被剔除")
    void filenameShouldCarryTimestampAndDropIllegalChars() {
        String name = ExportService.buildFilename("分区统计/2026:*?\"<>|", "csv");
        assertThat(name).matches(".*_\\d{14}\\.csv");
        assertThat(name).doesNotContain("/", ":", "*", "?", "\"", "<", ">", "|");
        assertThat(name).startsWith("分区统计2026");
    }

    @Test
    @DisplayName("前缀为空回落 export，超长截到 50 字符")
    void filenameShouldFallbackAndTruncate() {
        assertThat(ExportService.buildFilename(null, "xlsx")).matches("export_\\d{14}\\.xlsx");
        assertThat(ExportService.buildFilename("   ", "csv")).matches("export_\\d{14}\\.csv");
        String longName = "长".repeat(80);
        String name = ExportService.buildFilename(longName, "csv");
        assertThat(name.substring(0, name.lastIndexOf('_')).length()).isLessThanOrEqualTo(50);
    }

    @Test
    @DisplayName("type / format 非枚举返回 1001")
    void shouldRejectUnknownTypeOrFormat() {
        assertThatThrownBy(() -> exportService.export(req("PDF", "csv", Map.of())))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.INVALID_PARAM));

        assertThatThrownBy(() -> exportService.export(req("STAT_DISTRICT", "png", Map.of("level", "street"))))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.INVALID_PARAM));
    }

    @Test
    @DisplayName("STAT_DISTRICT 缺 level、ANALYSIS 缺 taskId 均返回 1001")
    void shouldRequireMandatoryParams() {
        assertThatThrownBy(() -> exportService.export(req("STAT_DISTRICT", "csv", Map.of())))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.INVALID_PARAM));

        Map<String, Object> params = new HashMap<>();
        assertThatThrownBy(() -> exportService.export(req("ANALYSIS", "csv", params)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.INVALID_PARAM));
    }

    @Test
    @DisplayName("Content-Disposition 同时给 ASCII 回落名与 filename*")
    void contentDispositionShouldCarryUtf8Filename() {
        String header = ExportController.contentDisposition("分区统计_20261130120000.csv");
        assertThat(header).startsWith("attachment; filename=\"");
        assertThat(header).contains("filename*=UTF-8''");
        assertThat(header).doesNotContain("\r", "\n");
        // 中文字节必须以百分号编码出现在 filename* 中
        assertThat(header).contains("%E5%88%86%E5%8C%BA%E7%BB%9F%E8%AE%A1");
        // ASCII 回落名保留时间戳，否则同目录连续导出会互相覆盖
        assertThat(header).contains("filename=\"export_20261130120000.csv\"");
    }

    @Test
    @DisplayName("ASCII 前缀原样保留，纯中文无时间戳时回落成 export")
    void contentDispositionAsciiFallback() {
        assertThat(ExportController.contentDisposition("stat_20261130120000.xlsx"))
                .contains("filename=\"stat_20261130120000.xlsx\"");
        assertThat(ExportController.contentDisposition("分区统计.csv"))
                .contains("filename=\"export.csv\"");
        // 引号与路径分隔符绝不能进头，防头部注入
        assertThat(ExportController.contentDisposition("a\"b/分区_20261130120000.csv"))
                .doesNotContain("\"a\"b");
    }

    private static Map<String, String> unzip(byte[] bytes) throws IOException {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }
}
