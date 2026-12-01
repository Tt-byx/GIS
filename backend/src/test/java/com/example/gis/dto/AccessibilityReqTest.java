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
 *   <li>联调期旧拼写（{@code threshold}/{@code decayType}）<b>不再</b>被识别，
 *       绑完是 null，交由 1001 拒绝——别名已随前端改名删除，防止契约与实际能收的字段漂移。</li>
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
    @DisplayName("旧拼写 threshold / decayType 已不识别，按缺字段处理")
    void shouldNotBindLegacyNames() throws Exception {
        AccessibilityReq req = parse("""
                {"categoryL1":"MED","categoryL2":"CHC","threshold":15,"decayType":"GAUSSIAN"}
                """);
        // categoryL2 仍是契约名，能绑上；另两个是旧名，必须落空
        assertThat(req.getCategoryL2()).isEqualTo("CHC");
        assertThat(req.getThresholdMinutes()).isNull();
        assertThat(req.getDecay()).isNull();
    }

    @Test
    @DisplayName("字段留空时仍是 null，交由 1001 处理，不会被默认值掩盖")
    void shouldLeaveMissingFieldsNull() throws Exception {
        AccessibilityReq req = parse("{\"categoryL2\":\"CHC\"}");
        assertThat(req.getThresholdMinutes()).isNull();
        assertThat(req.getDecay()).isNull();
    }
}
