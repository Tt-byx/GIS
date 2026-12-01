package com.example.gis.service;

import com.example.gis.dto.FacilityDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CHK-TEST-BE-MAPPING · 设施属性字段映射（SPEC/06 §4.7、SPEC/02 §6.2/§6.3）。
 *
 * <p>这一类断言的价值不在"能取到值"，而在<b>名字必须逐字对</b>：
 * 库内原名（{@code CAT_L1}/{@code DISTRICT}/{@code CAP_UNIT}…）一旦漏到对外 JSON，
 * 前端按契约写的 {@code item.categoryL1} 就全是 {@code undefined}，且 grep 不到报错。
 */
@DisplayName("CHK-TEST-BE-MAPPING 字段映射")
class FieldMappingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 一条完整的 GDB 属性行，字段名用 IGServer 返回的大写原名。 */
    private static Map<String, Object> fullRow() {
        Map<String, Object> row = new HashMap<>();
        row.put("FAC_CODE", "420107-EDU-PRI-0001");
        row.put("NAME", "红钢城小学");
        row.put("NAME_RAW", "红钢城小学（本部）");
        row.put("CAT_L1", "EDU");
        row.put("CAT_L2", "PRI");
        row.put("CAT_L3", "小学");
        row.put("ADDRESS", "青山区红钢城街1号");
        row.put("DISTRICT_CODE", "420107");
        row.put("DISTRICT", "青山区");
        row.put("STREET_CODE", "420107001");
        row.put("STREET", "红钢城街道");
        row.put("COMMUNITY", "红钢城社区");
        row.put("LON", 114.3726481234);
        row.put("LAT", 30.5081234567);
        row.put("CAPACITY", 1200);
        row.put("CAP_UNIT", "人");
        row.put("AREA", 8600.5);
        row.put("LEVEL", "A");
        row.put("STATUS", "正常");
        row.put("SRC_TYPE", "高德");
        row.put("SRC_DETAIL", "POI-123");
        row.put("SRC_DATE", "2026-11-05T00:00:00");
        row.put("CONFIDENCE", "0.92");
        row.put("REMARK", "主校区");
        // 内部字段：即便上游给了，也不许出现在对外表示里
        row.put("FID", 42);
        row.put("OBJECTID", 42);
        return row;
    }

    @Test
    @DisplayName("五条例外映射：CAT_L1/DISTRICT/STREET/COMMUNITY/CAP_UNIT 逐条改成对外名")
    void shouldApplyFiveExceptionalMappings() {
        FacilityDto dto = FacilityService.toDto(fullRow());

        assertThat(dto.getCategoryL1()).isEqualTo("EDU");          // CAT_L1 → categoryL1
        assertThat(dto.getCategoryL2()).isEqualTo("PRI");          // CAT_L2 → categoryL2
        assertThat(dto.getCategoryL3()).isEqualTo("小学");          // CAT_L3 → categoryL3
        assertThat(dto.getDistrictCode()).isEqualTo("420107");
        assertThat(dto.getDistrictName()).isEqualTo("青山区");      // DISTRICT → districtName
        assertThat(dto.getStreetCode()).isEqualTo("420107001");
        assertThat(dto.getStreetName()).isEqualTo("红钢城街道");     // STREET → streetName
        assertThat(dto.getCommunityName()).isEqualTo("红钢城社区");  // COMMUNITY → communityName
        assertThat(dto.getCapacity()).isEqualTo(1200.0);
        assertThat(dto.getCapacityUnit()).isEqualTo("人");          // CAP_UNIT → capacityUnit
    }

    @Test
    @DisplayName("对外 JSON 恰 24 键，且不含 FID/OBJECTID/CAT_L1/DISTRICT/CAP_UNIT 等库内原名")
    void shouldSerializeExactlyTwentyFourContractKeys() throws Exception {
        Map<String, Object> json = MAPPER.readValue(
                MAPPER.writeValueAsString(FacilityService.toDto(fullRow())),
                MAPPER.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));

        assertThat(json).hasSize(24);
        // 契约里的 5 处例外 + 几个容易被漏掉的键
        assertThat(json).containsKeys("facCode", "categoryL1", "districtName",
                "streetName", "communityName", "capacityUnit", "srcDate");
        // 库内原名与内部字段一个都不许出现
        assertThat(json.keySet()).doesNotContain("FID", "OBJECTID", "fid", "objectId",
                "CAT_L1", "CAT_L2", "CAT_L3", "DISTRICT", "STREET", "COMMUNITY",
                "DISTRICT_CODE", "STREET_CODE", "CAP_UNIT", "NAME_RAW", "SRC_DATE");
    }

    @Test
    @DisplayName("空串与缺失一律 null，MUST NOT 用 0 或 \"\" 顶替；坐标 6 位、日期截到天")
    void shouldKeepNullAndNormalizeValues() throws Exception {
        Map<String, Object> row = new HashMap<>();
        row.put("FAC_CODE", "420105-MED-CHC-0002");
        row.put("NAME", "  ");            // 空白 → null
        row.put("CAP_UNIT", "");          // 空串 → null
        row.put("CAPACITY", "N/A");       // 非数值 → null，不抛异常
        row.put("LON", "114.3726481234"); // 字符串数值也要接住，并按 6 位小数收敛
        row.put("LAT", 30.5);
        row.put("SRC_DATE", 1793836800000L); // epoch 毫秒 → Asia/Shanghai 的日期

        FacilityDto dto = FacilityService.toDto(row);

        assertThat(dto.getName()).isNull();
        assertThat(dto.getCapacityUnit()).isNull();
        assertThat(dto.getCapacity()).isNull();
        assertThat(dto.getLon()).isEqualTo(114.372648);
        assertThat(dto.getLat()).isEqualTo(30.5);
        assertThat(dto.getSrcDate()).isEqualTo("2026-11-05");

        // 全 null 的 DTO 序列化后仍是 24 个键（A-06：不省略键）
        Map<String, Object> json = MAPPER.readValue(
                MAPPER.writeValueAsString(FacilityDto.class.getDeclaredConstructor().newInstance()),
                MAPPER.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
        assertThat(json).hasSize(24);
        assertThat(new TreeSet<>(json.keySet()))
                .isEqualTo(new TreeSet<>(Set.of("facCode", "name", "nameRaw", "categoryL1",
                        "categoryL2", "categoryL3", "address", "districtCode", "districtName",
                        "streetCode", "streetName", "communityName", "lon", "lat", "capacity",
                        "capacityUnit", "area", "level", "status", "srcType", "srcDetail",
                        "srcDate", "confidence", "remark")));
    }
}
