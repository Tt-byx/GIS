package com.example.gis.service;

import com.example.gis.dto.AccessibilityResp;
import com.example.gis.service.AccessibilityService.Decay;
import com.example.gis.service.AccessibilityService.Resident;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * API-06 幂等缓存单测（SPEC/03 A-25：相同 params 24h 内返回相同 taskId 且 elapsedMs=0）。
 *
 * <p>只测缓存读取这一段：{@code JdbcTemplate} 用 mock 喂两段查询结果，
 * 不碰 CSV、OD 矩阵与真实数据库。
 */
@DisplayName("可达性幂等缓存")
class AccessibilityCacheTest {

    private static final int THRESHOLD = 15;
    private static final String TASK_ID = "AC-20261201-0001";

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AccessibilityService service = new AccessibilityService(jdbc, new ObjectMapper());

    /** 与 {categoryL2, thresholdMinutes, decay, capacityField, districtCode} 一一对应的指纹。 */
    private String fingerprint(String decay) {
        return service.fingerprint("CHC", THRESHOLD, Decay.valueOf(decay), null);
    }

    private static Resident resident(String code) {
        return new Resident(code, "社区-" + code, "420107", 1000, 114.3, 30.5);
    }

    private static Map<String, Object> row(String code, String score) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("UNIT_CODE", code);
        row.put("UNIT_NAME", "社区-" + code);
        row.put("LON", 114.3);
        row.put("LAT", 30.5);
        row.put("SCORE", new BigDecimal(score));
        row.put("LEVEL", score.compareTo("0.001") > 0 ? 3 : 1);
        return row;
    }

    private void stubTask(String paramsJson, List<Map<String, Object>> rows) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("TASK_ID", TASK_ID);
        task.put("PARAMS_JSON", paramsJson);
        when(jdbc.queryForList(anyString(), eq(AccessibilityService.TASK_TYPE), anyInt()))
                .thenReturn(List.of(task));
        when(jdbc.queryForList(anyString(), eq(TASK_ID), eq(THRESHOLD)))
                .thenReturn(rows);
    }

    @Test
    @DisplayName("同参数命中：taskId 复用、elapsedMs=0、breaks 仍为 6 个数")
    void shouldReuseTaskWhenFingerprintMatches() {
        stubTask(fingerprint("GAUSSIAN"), List.of(row("R1", "0.0006"), row("R2", "0.0020")));

        AccessibilityResp resp = service.loadCache(fingerprint("GAUSSIAN"), Decay.GAUSSIAN, THRESHOLD,
                List.of(resident("R1"), resident("R2")), false);

        assertThat(resp).isNotNull();
        assertThat(resp.getTaskId()).isEqualTo(TASK_ID);
        assertThat(resp.getElapsedMs()).isZero();
        assertThat(resp.getDecay()).isEqualTo("GAUSSIAN");
        assertThat(resp.getBreaks()).hasSize(6);
        assertThat(resp.getResults()).hasSize(2);
        assertThat(resp.getResults().get(0).getUnitCode()).isEqualTo("R1");
    }

    @Test
    @DisplayName("结果按居住点顺序重排，与首次计算逐条同序")
    void shouldKeepResidentOrder() {
        // 库里按主键序返回 420105 → 420107，但计算结果顺序是居住点表顺序 420107 在前
        stubTask(fingerprint("GAUSSIAN"),
                List.of(row("420105-RES-0001", "0.0115"), row("420107-RES-0001", "0.0006")));

        AccessibilityResp resp = service.loadCache(fingerprint("GAUSSIAN"), Decay.GAUSSIAN, THRESHOLD,
                List.of(resident("420107-RES-0001"), resident("420105-RES-0001")), false);

        assertThat(resp).isNotNull();
        assertThat(resp.getResults())
                .extracting(AccessibilityResp.Item::getUnitCode)
                .containsExactly("420107-RES-0001", "420105-RES-0001");
    }

    @Test
    @DisplayName("历史任务存的是请求体原样（键序不同、capacityField 为 null），规范化后仍能命中")
    void shouldMatchLegacyParamsJson() {
        String legacy = "{\"categoryL2\":\"CHC\",\"thresholdMinutes\":15,\"decay\":\"GAUSSIAN\","
                + "\"capacityField\":null,\"districtCode\":null}";
        stubTask(legacy, List.of(row("R1", "0.0006")));

        AccessibilityResp resp = service.loadCache(fingerprint("GAUSSIAN"), Decay.GAUSSIAN, THRESHOLD,
                List.of(resident("R1")), false);

        assertThat(resp).isNotNull();
        assertThat(resp.getTaskId()).isEqualTo(TASK_ID);
    }

    @Test
    @DisplayName("衰减函数不同不命中，避免把 GAUSSIAN 的结果当 LINEAR 返回")
    void shouldMissWhenDecayDiffers() {
        stubTask(fingerprint("GAUSSIAN"), List.of(row("R1", "0.0006")));

        assertThat(service.loadCache(fingerprint("LINEAR"), Decay.LINEAR, THRESHOLD,
                List.of(resident("R1")), false)).isNull();
    }

    @Test
    @DisplayName("居住点对不上（数据重跑过）不命中，旧快照作废")
    void shouldMissWhenResidentSetChanged() {
        stubTask(fingerprint("GAUSSIAN"), List.of(row("R1", "0.0006")));

        List<Resident> changed = new ArrayList<>(List.of(resident("R1"), resident("R2")));
        assertThat(service.loadCache(fingerprint("GAUSSIAN"), Decay.GAUSSIAN, THRESHOLD, changed, false))
                .isNull();
    }

    @Test
    @DisplayName("没有任何成功任务时直接返回 null，走正常计算")
    void shouldMissWhenNoSuccessTask() {
        when(jdbc.queryForList(anyString(), eq(AccessibilityService.TASK_TYPE), anyInt()))
                .thenReturn(List.of());

        assertThat(service.loadCache(fingerprint("GAUSSIAN"), Decay.GAUSSIAN, THRESHOLD,
                List.of(resident("R1")), false)).isNull();
    }
}
