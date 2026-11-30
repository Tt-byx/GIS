package com.example.gis.dto;

import lombok.Data;

import java.util.Map;

/**
 * API-07 导出请求体（SPEC/03-api-contract.md §9，机器可读定义见 api/openapi.yaml ExportReq）。
 *
 * <p>{@code params} 的结构由 docs/接口约定.md §9 ④ 拍板：
 * <ul>
 *   <li>{@code STAT_DISTRICT}：与 API-04 同名同值 —— {@code level}（必填）、
 *       {@code categoryL1}（默认 ALL）、{@code metric}（默认 count）、{@code districtCode}（可选）；</li>
 *   <li>{@code COVERAGE}：{@code categoryL2}（可选）、{@code thresholdMin}（可选）、
 *       {@code dataDate}（可选，缺省取最新版本）；</li>
 *   <li>{@code ANALYSIS}：{@code taskId}（必填），取 ANALYSIS_RESULT 快照。</li>
 * </ul>
 *
 * <p>用 {@code Map} 而不是为三种类型各建 DTO：三类参数并集只有 5 个键，
 * 且契约明确写"与界面当前筛选条件一致"，强类型会把新增参数变成编译期错误。
 */
@Data
public class ExportReq {

    /** STAT_DISTRICT / COVERAGE / ANALYSIS，枚举外 → 1001。 */
    private String type;

    /** xlsx / csv，枚举外 → 1001。 */
    private String format;

    /** 筛选条件快照，原样写进 EXPORT_LOG.PARAMS_JSON 供审计复现。 */
    private Map<String, Object> params;

    /** 文件名前缀，不含扩展名与时间戳；缺省 export。 */
    private String filename;
}
