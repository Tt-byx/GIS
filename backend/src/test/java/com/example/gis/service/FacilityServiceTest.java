package com.example.gis.service;

import com.example.gis.client.IgsClient;
import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.dto.FacilityDto;
import com.example.gis.dto.PageResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * API-02 设施查询单元测试（T-024 DoD）。
 *
 * <p>覆盖契约 §4 的五条业务规则、错误码 1001/1002，以及 02 §6.2 的字段映射。
 * IGServer 用 Mock 替身，断言的是"发给谁、发什么"，不依赖 IGServer 是否在线。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("API-02 设施查询")
class FacilityServiceTest {

    @Mock
    private IgsClient igsClient;

    @InjectMocks
    private FacilityService facilityService;

    private static Map<String, Object> attrs(Object... kv) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    // ---------------------------------------------------------------- 参数与 WHERE

    @Test
    @DisplayName("空参数只保留默认状态条件，不拼 AND x = ''")
    void shouldIgnoreEmptyParams() {
        when(igsClient.queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new IgsClient.FeaturePage(0, List.of()));

        PageResult<FacilityDto> result = facilityService.query(
                null, "  ", null, "", null, null, 1, 20);

        ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
        verify(igsClient).queryFeaturePage(eq(FacilityService.LAYER_FACILITY), where.capture(),
                eq(FacilityService.OUT_FIELDS), eq(FacilityService.ORDER_BY), eq(1), eq(20));

        assertThat(where.getValue()).isEqualTo("STATUS = '正常'");
        assertThat(where.getValue()).doesNotContain("= ''");
        assertThat(result.getTotal()).isZero();
        assertThat(result.getList()).isEmpty();
        assertThat(result.getPage()).isEqualTo(1);
        assertThat(result.getSize()).isEqualTo(20);
    }

    @Test
    @DisplayName("status=ALL 时不加状态条件，全空时 WHERE 为空串")
    void shouldDropStatusWhenAll() {
        when(igsClient.queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new IgsClient.FeaturePage(0, List.of()));

        facilityService.query(null, null, null, null, null, "ALL", 1, 20);

        ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
        verify(igsClient).queryFeaturePage(anyString(), where.capture(), anyString(), anyString(), anyInt(), anyInt());
        assertThat(where.getValue()).isEmpty();
    }

    @Test
    @DisplayName("多条件按 AND 组合，keyword 转成 LIKE 且剔除 % _ 通配符")
    void shouldBuildAndWhereWithEscapedKeyword() {
        when(igsClient.queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new IgsClient.FeaturePage(0, List.of()));

        facilityService.query("MED", "CHC", "420107", "420107001", "红'50%_", "正常", 2, 10);

        ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
        verify(igsClient).queryFeaturePage(anyString(), where.capture(), anyString(), anyString(), eq(2), eq(10));

        assertThat(where.getValue())
                .isEqualTo("CAT_L1 = 'MED' AND CAT_L2 = 'CHC' AND DISTRICT_CODE = 420107"
                        + " AND STREET_CODE = '420107001'"
                        + " AND NAME LIKE '%红''50%'"
                        + " AND STATUS = '正常'");
    }

    @Test
    @DisplayName("keyword 只由通配符组成时返回空页，不退化成全表匹配")
    void shouldReturnEmptyWhenKeywordIsOnlyWildcards() {
        // 2026-12-04 修复：keyword=% 或 _ 剥离后为空的旧实现直接把条件丢掉，等于查询全部 5534 条
        PageResult<FacilityDto> result = facilityService.query(null, null, null, null, "%_%", "ALL", 1, 20);

        assertThat(result.getTotal()).isZero();
        assertThat(result.getList()).isEmpty();
        assertThat(result.getPage()).isEqualTo(1);
        verify(igsClient, never())
                .queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("夹在关键字里的通配符被剥离，剩余部分仍按包含匹配")
    void shouldStripWildcardsInsideKeyword() {
        when(igsClient.queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new IgsClient.FeaturePage(0, List.of()));

        facilityService.query(null, null, null, null, "%红%钢_城%", "ALL", 1, 20);

        ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
        verify(igsClient).queryFeaturePage(anyString(), where.capture(), anyString(), anyString(), anyInt(), anyInt());
        assertThat(where.getValue()).isEqualTo("NAME LIKE '%红钢城%'");
    }

    @Test
    @DisplayName("输出字段白名单不含 FID / OBJECTID，避免内部字段外泄")
    void shouldExcludeInternalFields() {
        // 按逗号切分后逐个比对：不能用 contains("FID")，CONFIDENCE 里就含 FID 三个字母
        List<String> fields = List.of(FacilityService.OUT_FIELDS.split(","));
        assertThat(fields).doesNotContain("FID", "OBJECTID", "OBJECT_ID", "*");
        assertThat(fields).contains("FAC_CODE", "CAT_L1", "DISTRICT", "CAP_UNIT");
        assertThat(fields).hasSize(24);
    }

    // ---------------------------------------------------------------- 越界与枚举

    @Test
    @DisplayName("size > 200 返回 1002，且不发起 IGServer 调用")
    void shouldRejectOversizedPage() {
        assertThatThrownBy(() -> facilityService.query(null, null, null, null, null, null, 1, 201))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.OUT_OF_RANGE));
        verify(igsClient, never()).queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("page < 1 返回 1001")
    void shouldRejectInvalidPage() {
        assertThatThrownBy(() -> facilityService.query(null, null, null, null, null, null, 0, 20))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.INVALID_PARAM));
    }

    @Test
    @DisplayName("categoryL1 非枚举返回 1002")
    void shouldRejectUnknownCategoryL1() {
        assertThatThrownBy(() -> facilityService.query("XXX", null, null, null, null, null, 1, 20))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.OUT_OF_RANGE));
    }

    @Test
    @DisplayName("streetCode 非 9 位数字返回 1001")
    void shouldRejectMalformedStreetCode() {
        assertThatThrownBy(() -> facilityService.query(null, null, null, "42'; DROP", null, null, 1, 20))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.INVALID_PARAM));
    }

    @Test
    @DisplayName("keyword 超 50 字返回 1002")
    void shouldRejectTooLongKeyword() {
        assertThatThrownBy(() -> facilityService.query(null, null, null, null, "设".repeat(51), null, 1, 20))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.OUT_OF_RANGE));
    }

    @Test
    @DisplayName("status 非枚举返回 1002")
    void shouldRejectUnknownStatus() {
        assertThatThrownBy(() -> facilityService.query(null, null, null, null, null, "已拆除", 1, 20))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.OUT_OF_RANGE));
    }

    // ---------------------------------------------------------------- 字段映射

    @Test
    @DisplayName("属性按 02 §6.2 映射，total 取总数而非当前页条数")
    void shouldMapAttributesAndKeepTotal() {
        Map<String, Object> row = attrs(
                "FAC_CODE", "420107-MED-CHC-0007",
                "NAME", "红钢城街社区卫生服务中心",
                "NAME_RAW", "武汉市青山区红钢城街社区卫生服务中心",
                "CAT_L1", "MED",
                "CAT_L2", "CHC",
                "CAT_L3", "社区卫生服务中心",
                "ADDRESS", "红钢城大街 100 号",
                "DISTRICT_CODE", "420107",
                "DISTRICT", "青山区",
                "STREET_CODE", "420107001",
                "STREET", "红钢城街道",
                "COMMUNITY", "红钢城社区",
                "LON", 114.3987654321,
                "LAT", "30.5123454",
                "CAPACITY", 120,
                "CAP_UNIT", "床位",
                "AREA", 15000,
                "LEVEL", "一级",
                "STATUS", "正常",
                "SRC_TYPE", "政府名录",
                "SRC_DETAIL", "武汉市小学一览表 2026",
                // IGServer 的 DATE 常见为 epoch 毫秒（2026-11-05 00:00:00 +08）
                "SRC_DATE", 1793836800000L,
                "CONFIDENCE", "高",
                "REMARK", "");
        when(igsClient.queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new IgsClient.FeaturePage(42, List.of(row)));

        PageResult<FacilityDto> result = facilityService.query(null, null, null, null, null, "ALL", 1, 20);

        assertThat(result.getTotal()).isEqualTo(42);
        assertThat(result.getList()).hasSize(1);
        FacilityDto dto = result.getList().get(0);
        assertThat(dto.getFacCode()).isEqualTo("420107-MED-CHC-0007");
        assertThat(dto.getCategoryL1()).isEqualTo("MED");
        assertThat(dto.getDistrictName()).isEqualTo("青山区");
        assertThat(dto.getStreetName()).isEqualTo("红钢城街道");
        assertThat(dto.getCommunityName()).isEqualTo("红钢城社区");
        assertThat(dto.getCapacityUnit()).isEqualTo("床位");
        assertThat(dto.getLon()).isEqualTo(114.398765);
        assertThat(dto.getLat()).isEqualTo(30.512345);
        assertThat(dto.getSrcDate()).isEqualTo("2026-11-05");
        // 空串一律归 null，前端按 null 显示"—"
        assertThat(dto.getRemark()).isNull();
    }

    @Test
    @DisplayName("size 上限恰好 200 放行")
    void shouldAllowMaxPageSize() {
        when(igsClient.queryFeaturePage(anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new IgsClient.FeaturePage(0, List.of()));

        PageResult<FacilityDto> result = facilityService.query(null, null, null, null, null, "ALL", 1, 200);

        assertThat(result.getSize()).isEqualTo(200);
    }
}
