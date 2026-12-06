package com.example.gis.service;

import com.example.gis.client.IgsClient;
import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.dto.FacilityDto;
import com.example.gis.dto.PageResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * API-02 设施查询（SPEC/03-api-contract.md §4）。
 *
 * <p>数据源：IGServer 要素服务的 FACILITY 图层（图层索引 0），本接口是"转发 + 字段映射"，
 * 不做任何本地缓存或二次过滤（契约规则 5、禁止事项 1）。
 *
 * <p>实现的四条硬约束：
 * <ol>
 *   <li>参数以 AND 组合，空值一律忽略，MUST NOT 拼出 {@code AND x = ''}；</li>
 *   <li>{@code keyword} 转成 {@code LIKE '%kw%'}：{@code '} 双写转义，{@code %}、{@code _}
 *       因 IGServer 10.7 不支持 ESCAPE 而剥离；剥离后为空按无匹配返回空页，MUST NOT 拼成全表匹配；</li>
 *   <li>排序固定 {@code FAC_CODE ASC}，保证翻页不重不漏；</li>
 *   <li>输出字段白名单显式列举，{@code FID}、{@code OBJECTID} 不可能被抓出来（A-05）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FacilityService {

    /** SPEC §11.2：LAYER_FACILITY = 0。 */
    static final String LAYER_FACILITY = "0";

    /**
     * 输出字段白名单，顺序与 02-data-model.md §6.2 一致。
     * MUST NOT 用 {@code "*"}：IGServer 会连带返回 FID/OBJECTID，一旦透传就是 A-05 违规。
     */
    static final String OUT_FIELDS = String.join(",",
            "FAC_CODE", "NAME", "NAME_RAW", "CAT_L1", "CAT_L2", "CAT_L3", "ADDRESS",
            "DISTRICT_CODE", "DISTRICT", "STREET_CODE", "STREET", "COMMUNITY",
            "LON", "LAT", "CAPACITY", "CAP_UNIT", "AREA", "LEVEL", "STATUS",
            "SRC_TYPE", "SRC_DETAIL", "SRC_DATE", "CONFIDENCE", "REMARK");

    /** 稳定分页的唯一依据（契约规则 3）。 */
    static final String ORDER_BY = "FAC_CODE ASC";

    static final String STATUS_ALL = "ALL";
    /** 默认状态：契约 §4 请求参数默认值。Controller 的 defaultValue 直接引用，避免两处漂移。 */
    public static final String STATUS_DEFAULT = "正常";
    static final int MAX_PAGE_SIZE = 200;
    static final int MAX_KEYWORD_LENGTH = 50;

    private static final Set<String> CATEGORY_L1 = Set.of("EDU", "MED", "CUL", "WEL", "COM");
    private static final Set<String> DISTRICT_CODES = Set.of("420107", "420106", "420105");
    private static final Set<String> STATUSES = Set.of("正常", "停办", "在建", "未知");

    /** 中类编码约束：3 位以内字母数字（字典值形如 CHC/HSP），超范围一律按参数非法处理。 */
    private static final String CATEGORY_L2_PATTERN = "[A-Za-z0-9_]{1,10}";
    /** 街道编码：9 位数字（区码 6 位 + 街道 3 位）。 */
    private static final String STREET_CODE_PATTERN = "\\d{9}";

    private final IgsClient igsClient;

    /**
     * 分页查询设施。
     *
     * @param categoryL1  大类，枚举外 → 1002
     * @param categoryL2  中类，格式非法 → 1001
     * @param districtCode 行政区，枚举外 → 1002
     * @param streetCode  街道编码，非 9 位数字 → 1001
     * @param keyword     名称包含匹配，超 50 字 → 1002
     * @param status      状态，{@code ALL} 表示不筛
     * @param page        页码，从 1 开始
     * @param size        每页条数，1–200
     */
    public PageResult<FacilityDto> query(String categoryL1, String categoryL2, String districtCode,
                                         String streetCode, String keyword, String status,
                                         int page, int size) {
        String cat1 = normalizeCategoryL1(categoryL1);
        String cat2 = normalizeByPattern(categoryL2, CATEGORY_L2_PATTERN);
        String district = normalizeDistrict(districtCode);
        String street = normalizeByPattern(streetCode, STREET_CODE_PATTERN);
        String kw = normalizeKeyword(keyword);
        String st = normalizeStatus(status);
        if (page < 1) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }

        // keyword 只由 % / _ 组成时，剔除通配符后没有可检索内容。若照常拼进 WHERE 会退化成
        // NAME LIKE '%%'——实测命中全表 5534 条，用户搜 "%" 却拿到全部数据。IGServer 10.7
        // 不支持 ESCAPE，无法按字面量匹配通配符，这里直接返回空页（语义上也没有名字含 %）。
        if (kw != null && stripWildcards(kw).isEmpty()) {
            log.debug("keyword 仅含通配符，按无匹配返回空页 kw={}", kw);
            return PageResult.of(0, page, size, List.of());
        }

        String where = buildWhere(cat1, cat2, district, street, kw, st);
        IgsClient.FeaturePage featurePage =
                igsClient.queryFeaturePage(LAYER_FACILITY, where, OUT_FIELDS, ORDER_BY, page, size);

        List<FacilityDto> list = new ArrayList<>(featurePage.rows().size());
        for (Map<String, Object> attrs : featurePage.rows()) {
            list.add(toDto(attrs));
        }
        log.debug("设施查询 where={} page={} size={} total={}", where, page, size, featurePage.total());
        return PageResult.of(featurePage.total(), page, size, list);
    }

    // ---------------------------------------------------------------- WHERE 拼装

    /**
     * 拼装 WHERE。值全部来自已校验/已转义的入参，空值不参与拼接，
     * 全空时返回空串由 client 兜底成 {@code 1=1}。
     */
    static String buildWhere(String cat1, String cat2, String district, String street,
                             String keyword, String status) {
        List<String> conditions = new ArrayList<>(6);
        if (cat1 != null) {
            conditions.add("CAT_L1 = " + literal(cat1));
        }
        if (cat2 != null) {
            conditions.add("CAT_L2 = " + literal(cat2));
        }
        if (district != null) {
            // GDB 里 DISTRICT_CODE 是整型（MapServer 元数据 esriFieldTypeInteger），
            // 用带引号的字符串比较永远匹配不到（实测 '420106' → 0，420106 → 2552）
            conditions.add("DISTRICT_CODE = " + numeric(district));
        }
        if (street != null) {
            conditions.add("STREET_CODE = " + literal(street));
        }
        if (keyword != null) {
            // IGServer 10.7 的 MapServer 不支持 ESCAPE 子句：带 ESCAPE '\' 时静默返回 0 行（实测
            // name like '%幼儿园%' 不带 ESCAPE 命中 327 条、带 ESCAPE 命中 0 条）。
            // 因此不能靠 LIKE 转义，改为剔除 % 与 _ 两个通配符，保证用户输入不被当成模式匹配。
            String kw = stripWildcards(keyword);
            if (!kw.isEmpty()) {
                conditions.add("NAME LIKE " + literal("%" + kw + "%"));
            }
        }
        // status=ALL 时不加状态条件（契约规则 4）
        if (status != null && !STATUS_ALL.equals(status)) {
            conditions.add("STATUS = " + literal(status));
        }
        return String.join(" AND ", conditions);
    }

    /**
     * 数值字面量：只允许纯数字，其余视为非法参数。
     * 用于 GDB 中整型的字段（如 {@code DISTRICT_CODE}），带引号会导致条件恒不成立。
     */
    private static String numeric(String value) {
        if (!value.matches("\\d{1,10}")) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        return value;
    }

    /** 单引号字面量：{@code '} 双写，避免闭合 SQL 片段。 */
    private static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /**
     * 剔除 LIKE 通配符（{@code %}、{@code _}）。
     * IGServer 10.7 不支持 ESCAPE，只能靠剥离保证用户输入不被当作模式；
     * 剥离后为空说明关键字本身只有通配符，调用方须按"无匹配"处理，不能拼成全表匹配。
     *
     * @param keyword 已归一化的关键字（非 null）
     * @returns 可安全嵌入 LIKE 的关键字片段
     */
    static String stripWildcards(String keyword) {
        return keyword.replace("%", "").replace("_", "");
    }

    // ---------------------------------------------------------------- 属性映射

    /**
     * 属性行 → DTO。字段名映射严格按 02 §6.2 / §6.3；
     * {@code FID}/{@code OBJECTID} 不在白名单内，这里也刻意不读。
     */
    static FacilityDto toDto(Map<String, Object> attrs) {
        FacilityDto dto = new FacilityDto();
        dto.setFacCode(text(attrs, "FAC_CODE"));
        dto.setName(text(attrs, "NAME"));
        dto.setNameRaw(text(attrs, "NAME_RAW"));
        dto.setCategoryL1(text(attrs, "CAT_L1"));
        dto.setCategoryL2(text(attrs, "CAT_L2"));
        dto.setCategoryL3(text(attrs, "CAT_L3"));
        dto.setAddress(text(attrs, "ADDRESS"));
        dto.setDistrictCode(text(attrs, "DISTRICT_CODE"));
        dto.setDistrictName(text(attrs, "DISTRICT"));
        dto.setStreetCode(text(attrs, "STREET_CODE"));
        dto.setStreetName(text(attrs, "STREET"));
        dto.setCommunityName(text(attrs, "COMMUNITY"));
        dto.setLon(coord(attrs, "LON"));
        dto.setLat(coord(attrs, "LAT"));
        dto.setCapacity(number(attrs, "CAPACITY"));
        dto.setCapacityUnit(text(attrs, "CAP_UNIT"));
        dto.setArea(number(attrs, "AREA"));
        dto.setLevel(text(attrs, "LEVEL"));
        dto.setStatus(text(attrs, "STATUS"));
        dto.setSrcType(text(attrs, "SRC_TYPE"));
        dto.setSrcDetail(text(attrs, "SRC_DETAIL"));
        dto.setSrcDate(date(attrs, "SRC_DATE"));
        dto.setConfidence(text(attrs, "CONFIDENCE"));
        dto.setRemark(text(attrs, "REMARK"));
        return dto;
    }

    private static Object raw(Map<String, Object> attrs, String key) {
        if (attrs == null) {
            return null;
        }
        return attrs.get(key);
    }

    /** 空串视为 null：GDB 里空字符串与"没有值"对前端是同一件事，但 MUST NOT 返回 "" 之外的东西。 */
    private static String text(Map<String, Object> attrs, String key) {
        Object value = raw(attrs, key);
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static Double number(Map<String, Object> attrs, String key) {
        Object value = raw(attrs, key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 经纬度固定 6 位小数（A-08），多退少补，避免 114.37264800001 这种浮点噪声。 */
    private static Double coord(Map<String, Object> attrs, String key) {
        Double value = number(attrs, key);
        if (value == null) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).doubleValue();
    }

    /**
     * 采集日期统一成 {@code yyyy-MM-dd}（A-09）。
     * IGServer 的 DATE 字段可能序列化为 epoch 毫秒，也可能直接给字符串，两种都接住。
     */
    private static String date(Map<String, Object> attrs, String key) {
        Object value = raw(attrs, key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            long millis = n.longValue();
            if (millis <= 0) {
                return null;
            }
            return Instant.ofEpochMilli(millis)
                    .atZone(ZoneId.of("Asia/Shanghai"))
                    .toLocalDate()
                    .format(DateTimeFormatter.ISO_LOCAL_DATE);
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return null;
        }
        // 形如 2026-11-05T00:00:00 或 2026-11-05 12:00:00，一律截到日期部分
        if (s.length() >= 10 && s.charAt(4) == '-' && s.charAt(7) == '-') {
            String candidate = s.substring(0, 10);
            try {
                return LocalDate.parse(candidate).format(DateTimeFormatter.ISO_LOCAL_DATE);
            } catch (RuntimeException ignored) {
                return candidate;
            }
        }
        return s;
    }

    // ---------------------------------------------------------------- 参数归一

    private static String normalizeCategoryL1(String value) {
        String v = blankToNull(value);
        if (v == null) {
            return null;
        }
        String upper = v.toUpperCase(Locale.ROOT);
        if (!CATEGORY_L1.contains(upper)) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return upper;
    }

    private static String normalizeDistrict(String value) {
        String v = blankToNull(value);
        if (v == null) {
            return null;
        }
        if (!DISTRICT_CODES.contains(v)) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return v;
    }

    private static String normalizeStatus(String value) {
        String v = blankToNull(value);
        if (v == null) {
            return STATUS_DEFAULT;
        }
        if (!STATUS_ALL.equals(v) && !STATUSES.contains(v)) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return v;
    }

    private static String normalizeKeyword(String value) {
        String v = blankToNull(value);
        if (v != null && v.length() > MAX_KEYWORD_LENGTH) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return v;
    }

    private static String normalizeByPattern(String value, String pattern) {
        String v = blankToNull(value);
        if (v == null) {
            return null;
        }
        if (!v.matches(pattern)) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        return v;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
