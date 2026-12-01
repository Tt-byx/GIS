package com.example.gis.dto;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * API-06 请求体字段绑定（SPEC/03-api-contract.md §8）。
 *
 * <p>两类断言：
 * <ol>
 *   <li>契约字段名能绑上——这是唯一权威写法；</li>
 *   <li>联调期旧拼写（{@code threshold}/{@code decayType}）也能绑上——后端宽容输入，
 *       避免前端改名前每次调用都返回 1001。</li>
 * </ol>
 */
class AccessibilityReqTest {

    /** 与 Spring Boot 默认一致：未知字段不报错（categoryL1 这类多余键被忽略）。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static AccessibilityReq parse(String json) throws Exception {
        return MAPPER.readValue(json, AccessibilityReq.class);
    }

    @Test
    @DisplayName("契约字段名绑定成功")
    void shouldBindContractNames() throws Exception {
        AccessibilityReq req = parse("""
                {"categoryL2":"CHC","thresholdMinutes":10,"decay":"LINEAR","districtCode":"420107"}
                """);
        assertThat(req.getCategoryL2()).isEqualTo("CHC");
        assertThat(req.getThresholdMinutes()).isEqualTo(10);
        assertThat(req.getDecay()).isEqualTo("LINEAR");
        assertThat(req.getDistrictCode()).isEqualTo("420107");
    }

    @Test
    @DisplayName("旧拼写 threshold / decayType 兼容绑定，多余 categoryL1 被忽略")
    void shouldBindLegacyNames() throws Exception {
        AccessibilityReq req = parse("""
                {"categoryL1":"MED","categoryL2":"CHC","threshold":15,"decayType":"GAUSSIAN"}
                """);
        assertThat(req.getCategoryL2()).isEqualTo("CHC");
        assertThat(req.getThresholdMinutes()).isEqualTo(15);
        assertThat(req.getDecay()).isEqualTo("GAUSSIAN");
    }

    @Test
    @DisplayName("旧拼写留空时仍是 null，交由 1001 处理，不会被默认值掩盖")
    void shouldLeaveMissingFieldsNull() throws Exception {
        AccessibilityReq req = parse("{\"categoryL2\":\"CHC\"}");
        assertThat(req.getThresholdMinutes()).isNull();
        assertThat(req.getDecay()).isNull();
    }
}
