package com.example.gis.dto;

import lombok.Data;

/**
 * API-02 设施查询的对外表示（SPEC/02-data-model.md §6.2，接口契约 §4）。
 *
 * 两条硬约束：
 * 1. MUST NOT 出现 {@code fid}、{@code objectId}、{@code CAT_L1} 等库内原名（A-05、A-21）；
 * 2. 有值域但当前无值的字段返回 {@code null} 而不省略键，也 MUST NOT 用 0 代替（A-06、A-23）。
 *
 * 五处例外映射（02 §6.3）在本类体现为字段名本身：
 * {@code categoryL1/L2/L3}（展开 CAT）、{@code districtName/streetName/communityName}
 * （与 code 区分）、{@code capacityUnit}（展开 CAP）。
 */
@Data
public class FacilityDto {

    /** 设施唯一编码，格式 区码-大类-中类-四位序号。 */
    private String facCode;

    /** 标准化名称。 */
    private String name;

    /** 原始名称（采集值）。 */
    private String nameRaw;

    /** 大类 EDU/MED/CUL/WEL/COM。 */
    private String categoryL1;

    /** 中类编码，取值见 API-01 字典。 */
    private String categoryL2;

    /** 小类名称。 */
    private String categoryL3;

    private String address;

    private String districtCode;

    /** 行政区名称。 */
    private String districtName;

    private String streetCode;

    /** 街道名称。 */
    private String streetName;

    /** 社区名称。 */
    private String communityName;

    /** 经度（CGCS2000），6 位小数。 */
    private Double lon;

    /** 纬度（CGCS2000），6 位小数。 */
    private Double lat;

    /** 服务能力数值。 */
    private Double capacity;

    /** 能力单位（床位/学位/…）。 */
    private String capacityUnit;

    /** 建筑面积（㎡）。 */
    private Double area;

    /** 等级。 */
    private String level;

    /** 运营状态：正常/停办/在建/未知。 */
    private String status;

    private String srcType;

    private String srcDetail;

    /** 采集日期，固定 yyyy-MM-dd（A-09）。 */
    private String srcDate;

    private String confidence;

    private String remark;
}
