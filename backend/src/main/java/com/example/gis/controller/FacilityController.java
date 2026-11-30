package com.example.gis.controller;

import com.example.gis.common.R;
import com.example.gis.dto.FacilityDto;
import com.example.gis.dto.PageResult;
import com.example.gis.service.FacilityService;
import com.example.gis.service.SuggestService;
import com.example.gis.service.SuggestService.SuggestItem;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 设施相关接口：API-02 属性查询（T-024）与 API-03 名称补全（T-025）。
 * Controller 只做参数接收与包装，校验与映射在 service。
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class FacilityController {

    private final SuggestService suggestService;
    private final FacilityService facilityService;

    /**
     * API-02：分页 + 多条件属性查询（契约 §4）。
     *
     * <p>空值参数由 service 忽略，不会拼成 {@code AND x = ''}；
     * {@code status} 默认 {@code 正常}，传 {@code ALL} 表示不筛状态。
     * {@code page < 1} → 1001；{@code size} 越界或枚举值非法 → 1002。
     */
    @GetMapping("/facilities")
    public R<PageResult<FacilityDto>> list(
            @RequestParam(value = "categoryL1", required = false) String categoryL1,
            @RequestParam(value = "categoryL2", required = false) String categoryL2,
            @RequestParam(value = "districtCode", required = false) String districtCode,
            @RequestParam(value = "streetCode", required = false) String streetCode,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false, defaultValue = FacilityService.STATUS_DEFAULT) String status,
            @RequestParam(value = "page", required = false, defaultValue = "1") int page,
            @RequestParam(value = "size", required = false, defaultValue = "20") int size) {
        return R.ok(facilityService.query(
                categoryL1, categoryL2, districtCode, streetCode, keyword, status, page, size));
    }

    @GetMapping("/facilities/suggest")
    public R<SuggestResponse> suggest(@RequestParam("kw") String kw,
                                      @RequestParam(value = "city", required = false, defaultValue = "武汉") String city,
                                      @RequestParam(value = "limit", required = false, defaultValue = "10") int limit) {
        return R.ok(new SuggestResponse(suggestService.suggest(kw, city, limit)));
    }

    /** 契约要求 data 为 { list: [...] }，不是裸数组。 */
    public record SuggestResponse(List<SuggestItem> list) {
    }
}
