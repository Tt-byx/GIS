package com.example.gis.dto;

import lombok.Data;

import java.util.List;

/**
 * 分页响应体（SPEC/03-api-contract.md §2.5、§4）。
 *
 * 规则：
 * 1. {@code total} 是「满足条件的总数」，不是当前页条数（A-07）；
 * 2. 空结果 MUST 返回 {@code list = []}，MUST NOT 返回 {@code null}；
 * 3. {@code page} / {@code size} 原样回显请求值，便于前端对齐页码。
 *
 * @param <T> 列表元素类型
 */
@Data
public class PageResult<T> {

    private int total;
    private int page;
    private int size;
    private List<T> list;

    public static <T> PageResult<T> of(int total, int page, int size, List<T> list) {
        PageResult<T> result = new PageResult<>();
        result.setTotal(total);
        result.setPage(page);
        result.setSize(size);
        result.setList(list == null ? List.of() : list);
        return result;
    }
}
