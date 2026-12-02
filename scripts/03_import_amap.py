#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""T-010 配套 · 高德 POI 导出 CSV → FACILITY 契约

适用对象
--------
用 GaoDe-poi-crawler（GUI）或任意高德 Web 服务接口导出的 CSV。
该工具默认输出 **GBK** 编码，字段名取自高德 V5 响应：
    id, name, type, typecode, address, location,
    location_gcj02, lng_gcj02, lat_gcj02,
    lng_wgs84, lat_wgs84, pname, cityname, adname, adcode, tel

本脚本做四件事（其余留给 T-011/T-012）
--------------------------------------
1. 读 CSV：自动识别 GBK/UTF-8，自动匹配列名变体。
2. 坐标：优先用 `lng_wgs84/lat_wgs84`；没有则把 GCJ-02 转 WGS84。
   目标坐标系 WGS84 ≡ CGCS2000（厘米级），满足 `02-data-model.md`。
3. 分类：高德 `typecode` → 25 个中类，再用名称做二次细分
   （中学→初中/高中、医院→中医/专科/综合、社区→中心/服务站）。
4. 归区：用已缓存的区界做**空间连接**（`DM-07` 要求，MUST NOT 用手工录入），
   `adname` 只作交叉校验；落在三区外的点直接剔除并计数。

产出（`data/raw/`）
------------------
    amap_<CAT>_<date>.csv   五类设施，字段即 FACILITY 契约，可直接进 T-011
    amap_unmapped_<date>.csv 命中但无法归入 25 中类（高校、体育馆细分等）
    amap_stats_<date>.csv   区 × 大类 统计，替代 T-010 的"每格返回条数"日志

用法
----
    python scripts/03_import_amap.py data/raw/xxx.csv
    python scripts/03_import_amap.py a.csv b.csv --crs gcj02 --date 2026-11-18
    python scripts/03_import_amap.py --list-types      # 打印采集对照表
"""

from __future__ import annotations

import argparse
import csv
import io
import sys
from collections import Counter, defaultdict
from datetime import date
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace",
                           line_buffering=True)

from shapely.geometry import Point  # noqa: E402

import osm_common as oc  # noqa: E402

# ---------------------------------------------------------------- 高德分类映射

#: 精确 typecode → (CAT_L1, CAT_L2)。
#: 依据高德官方分类表（poi_temp.csv，915 条）逐条核对，非臆造。
EXACT: dict[str, tuple[str, str] | None] = {
    # 教育（14 科教文化服务 > 学校）
    "141204": ("EDU", "KIN"),
    "141203": ("EDU", "PRI"),
    "141202": ("EDU", "JUN"),      # 名称含"高中"再改判 SEN
    "141206": ("EDU", "VOC"),
    "141201": None,                # 高等院校：字典外
    # 医疗（09 医疗保健服务）
    "090100": ("MED", "HGE"),
    "090101": ("MED", "HGE"),
    "090102": ("MED", "CHC"),      # 卫生院，高德把社区卫生服务中心也归这里
    "090300": ("MED", "CLN"),
    # 文化体育
    "140500": ("CUL", "LIB"),
    "140100": ("CUL", "MUS"),
    "140200": ("CUL", "MUS"),      # 展览馆
    "140800": ("CUL", "CCC"),      # 文化宫
    "080101": ("CUL", "STD"),      # 综合体育馆
    "080111": ("CUL", "FIT"),      # 健身中心
    "080108": ("CUL", "FIT"),      # 户外健身场所
    "110101": ("CUL", "PRK"),
    # 社区服务
    "130501": ("COM", "POL"),      # 公安警察
    "120304": ("COM", "SVC"),      # 社区中心，名称含"服务站"改判 STA
}

#: 专科医院 090200–090211 整段映射为 HSP
for _i in range(0, 12):
    EXACT.setdefault(f"0902{_i:02d}", ("MED", "HSP"))

#: 前缀兜底：细分编码未列全时按中类归并
PREFIX: list[tuple[str, tuple[str, str]]] = [
    ("1412", ("EDU", "PRI")),      # 学校大类兜底
    ("0901", ("MED", "HGE")),
    ("0902", ("MED", "HSP")),
    ("0903", ("MED", "CLN")),
    ("1401", ("CUL", "MUS")),
    ("1405", ("CUL", "LIB")),
    ("1408", ("CUL", "CCC")),
    ("0801", ("CUL", "STD")),
    ("1101", ("CUL", "PRK")),
    ("1305", ("COM", "POL")),
]

#: 采集对照表：告诉使用者在 GUI 里勾哪些类型 / 补哪些关键词
COLLECT_GUIDE: list[tuple[str, str, str, str]] = [
    ("EDU", "KIN", "141204", "幼儿园"),
    ("EDU", "PRI", "141203", "小学"),
    ("EDU", "JUN", "141202", "中学（按名称判初中/高中）"),
    ("EDU", "SEN", "141202", "同中学，名称含「高中」自动归此类"),
    ("EDU", "VOC", "141206", "职业技术学校"),
    ("MED", "HGE", "090100 / 090101", "综合医院"),
    ("MED", "HSP", "090200–090211", "专科医院整段"),
    ("MED", "HTM", "090100", "⚠️无独立编码，须按名称含「中医」判"),
    ("MED", "CHC", "090102", "⚠️卫生院同码，按名称含「社区卫生服务」判"),
    ("MED", "CHS", "090102", "⚠️同上，站 vs 中心按名称判"),
    ("MED", "CLN", "090300", "诊所/门诊部"),
    ("CUL", "LIB", "140500", "图书馆"),
    ("CUL", "MUS", "140100 / 140200", "博物馆、展览馆"),
    ("CUL", "CCC", "140800", "文化宫（文化馆/站按名称）"),
    ("CUL", "STD", "080101", "综合体育馆"),
    ("CUL", "FIT", "080111 / 080108", "健身中心、户外健身"),
    ("CUL", "PRK", "110101", "公园"),
    ("WEL", "NUR", "—", "❌无对应类目，必须用关键词「养老院/敬老院」检索"),
    ("WEL", "CAR", "—", "❌无对应类目，关键词「养护院/护理院」"),
    ("WEL", "DAY", "—", "❌无对应类目，关键词「日间照料」"),
    ("WEL", "DIS", "—", "❌无对应类目，关键词「残疾人/康复中心」"),
    ("WEL", "CHW", "—", "❌无对应类目，关键词「儿童福利院」"),
    ("COM", "SVC", "120304", "社区中心（街道级）"),
    ("COM", "STA", "120304", "同码，名称含「服务站/党群」判为服务站"),
    ("COM", "POL", "130501", "公安警察/派出所"),
]

#: FACILITY 字段顺序，严格按 02-data-model.md §3.2
FIELDS = [
    "FAC_CODE", "NAME", "NAME_RAW", "CAT_L1", "CAT_L2", "CAT_L3",
    "ADDRESS", "DISTRICT_CODE", "DISTRICT", "STREET_CODE", "STREET",
    "COMMUNITY", "LON", "LAT", "CAPACITY", "CAP_UNIT", "AREA", "LEVEL",
    "STATUS", "SRC_TYPE", "SRC_DETAIL", "SRC_DATE", "CONFIDENCE", "REMARK",
]

#: 列名候选，兼容工具不同版本与手工改名
ALIASES: dict[str, list[str]] = {
    "name": ["name", "名称", "NAME", "poi_name"],
    "typecode": ["typecode", "类型编码", "TYPE_CODE", "type_code", "typecode_str"],
    "type": ["type", "类型", "TYPE", "category"],
    "address": ["address", "地址", "ADDRESS", "addr"],
    "adname": ["adname", "区县", "ADNAME", "district", "区"],
    "lng_wgs": ["lng_wgs84", "lon_wgs84", "wgs84_lng", "经度_wgs84"],
    "lat_wgs": ["lat_wgs84", "wgs84_lat", "纬度_wgs84"],
    "lng_gcj": ["lng_gcj02", "lon_gcj02", "经度", "lng", "lon", "lng_gcj"],
    "lat_gcj": ["lat_gcj02", "纬度", "lat", "lat_gcj"],
    "location": ["location", "location_gcj02", "坐标", "经纬度"],
    "id": ["id", "POI_ID", "poi_id", "uid"],
    "tel": ["tel", "电话"],
}


# ---------------------------------------------------------------- 读入

def read_csv_any(path: Path) -> list[dict]:
    """读 CSV，自动尝试 UTF-8-BOM / GBK / UTF-8。"""
    raw = path.read_bytes()
    enc = "gbk"
    for cand in ("utf-8-sig", "gbk", "utf-8"):
        try:
            text = raw.decode(cand)
            enc = cand
            break
        except UnicodeDecodeError:
            continue
    else:
        text = raw.decode("gbk", errors="replace")
        enc = "gbk(强制)"
        print(f"  [warn] {path.name} 编码无法确定，按 GBK 强制读取")

    text = text.lstrip("\ufeff")
    # 该工具偶发把表头写成多行/带空行，用 DictReader 容忍
    rdr = csv.DictReader(io.StringIO(text))
    rows = [r for r in rdr if any((v or "").strip() for v in r.values())]
    print(f"  [read] {path.name} 编码={enc} "
          f"{len(rows)} 行 {len(rdr.fieldnames or [])} 列")
    return rows


def pick(row: dict, key: str) -> str:
    """按别名取值。row 需先经 normalize_row 归一化键名。"""
    for cand in ALIASES.get(key, []):
        v = row.get(cand.strip().lower())
        if v is not None and str(v).strip():
            return str(v).strip()
    return ""


def normalize_row(row: dict) -> dict:
    """列名统一成小写去空格，避免别名匹配时反复重建字典。"""
    return {str(k).strip().lower(): v for k, v in row.items() if k}


def coords(row: dict, crs: str) -> tuple[float, float] | None:
    """返回 WGS84 经纬度；解析失败返回 None。"""
    lw, la = pick(row, "lng_wgs"), pick(row, "lat_wgs")
    if lw and la:
        try:
            return float(lw), float(la)
        except ValueError:
            pass

    lg, la2 = pick(row, "lng_gcj"), pick(row, "lat_gcj")
    if not (lg and la2):
        loc = pick(row, "location")
        if "," in loc:
            parts = [p for p in loc.replace("，", ",").split(",") if p.strip()]
            if len(parts) == 2:
                lg, la2 = parts[0].strip(), parts[1].strip()
    if not (lg and la2):
        return None
    try:
        lon, lat = float(lg), float(la2)
    except ValueError:
        return None

    if lon <= 0 or lat <= 0:                # 非法值，常见于"[]"占位
        return None
    if crs == "wgs84":
        return lon, lat
    return oc.gcj02_to_wgs84(lon, lat)


# ---------------------------------------------------------------- 分类

def classify_amap(typecode: str, type_str: str, name: str) -> tuple[str, str] | None:
    """高德 typecode + 分类串 + 名称 → 25 中类。"""
    code = (typecode or "").strip()
    cat = EXACT.get(code)

    if cat is None and code:
        if code in EXACT:                   # 明确标记为"字典外"
            return None
        for pre, val in PREFIX:
            if code.startswith(pre):
                cat = val
                break

    if cat is None:                         # 仅靠中文名兜底
        cat = _by_name(type_str + " " + name)
    if cat is None:
        return None

    # ---- 名称二次细分（高德把多个中类挤在一个码里的情形）
    l1, l2 = cat
    if l2 == "JUN" and "高中" in name:
        return "EDU", "SEN"
    if l2 == "HGE":
        if "中医" in name or "中西医" in name:
            return "MED", "HTM"
        if "社区卫生服务" in name:
            return "MED", "CHC" if "中心" in name else "CHS"
    if l2 == "CHC":
        if "社区卫生服务站" in name or "卫生服务站" in name:
            return "MED", "CHS"
        if "社区卫生服务中心" in name:
            return "MED", "CHC"
    if l2 in ("SVC", "STA"):
        if "服务站" in name or "党群" in name:
            return "COM", "STA"
        if "街道" in name or "服务中心" in name:
            return "COM", "SVC"
        if l1 == "COM" and l2 == "SVC" and "社区" in name:
            return "COM", "SVC"
    return cat


def _by_name(text: str) -> tuple[str, str] | None:
    """关键词兜底，主要服务高德缺类目的民政类设施。"""
    t = text or ""
    rules: list[tuple[tuple[str, ...], tuple[str, str]]] = [
        (("儿童福利",), ("WEL", "CHW")),
        (("日间照料", "日照中心", "托老"), ("WEL", "DAY")),
        (("养护院", "护理院"), ("WEL", "CAR")),
        (("残疾人", "助残", "康复中心"), ("WEL", "DIS")),
        (("养老院", "敬老院", "老年公寓", "颐养院", "福利院"), ("WEL", "NUR")),
        (("幼儿园", "幼稚园"), ("EDU", "KIN")),
        (("小学",), ("EDU", "PRI")),
        (("职业", "技工", "中专"), ("EDU", "VOC")),
        (("图书馆",), ("CUL", "LIB")),
        (("博物馆", "展览馆"), ("CUL", "MUS")),
        (("文化馆", "文化站", "文化宫"), ("CUL", "CCC")),
        (("体育馆", "体育场"), ("CUL", "STD")),
        (("全民健身",), ("CUL", "FIT")),
        (("公园",), ("CUL", "PRK")),
        (("派出所", "公安局"), ("COM", "POL")),
        (("社区服务站",), ("COM", "STA")),
        (("社区服务中心", "街道服务中心"), ("COM", "SVC")),
        (("社区卫生服务中心",), ("MED", "CHC")),
        (("社区卫生服务站",), ("MED", "CHS")),
        (("中医院",), ("MED", "HTM")),
        (("门诊", "诊所"), ("MED", "CLN")),
        (("高中",), ("EDU", "SEN")),
        (("初中", "中学"), ("EDU", "JUN")),
    ]
    for keys, val in rules:
        if any(k in t for k in keys):
            return val
    return None


# ---------------------------------------------------------------- 主流程

def main() -> int:
    ap = argparse.ArgumentParser(description="高德 POI CSV → FACILITY 契约")
    ap.add_argument("inputs", nargs="*", help="高德导出的 CSV 文件，可多个")
    ap.add_argument("--crs", default="gcj02", choices=["gcj02", "wgs84"],
                    help="CSV 内坐标的原始坐标系（有 lng_wgs84 列时自动优先用）")
    ap.add_argument("--date", default=date.today().isoformat())
    ap.add_argument("--list-types", action="store_true",
                    help="打印采集对照表后退出")
    args = ap.parse_args()

    if args.list_types or not args.inputs:
        print(f"{'大类':<6}{'中类':<6}{'高德 typecode':<18}说明 / 备注")
        print("-" * 88)
        for l1, l2, code, note in COLLECT_GUIDE:
            print(f"{l1:<6}{l2:<6}{code:<18}{note}")
        print(f"\n共 {len(COLLECT_GUIDE)} 个中类。"
              "带 ❌ 的必须改用关键词检索，勾类型采不到。")
        return 0

    geoms = {code: oc.fetch_district_geometry(code) for code in oc.DISTRICTS}

    kept: list[dict] = []
    unmapped: list[dict] = []
    dup_key: set[tuple[str, int, int]] = set()
    stats: dict[str, Counter] = defaultdict(Counter)
    drop_outside = 0
    drop_nocoord = 0
    drop_dup = 0

    for path_str in args.inputs:
        p = Path(path_str)
        if not p.exists():
            print(f"  [skip] 文件不存在：{p}")
            continue
        print(f"[读入] {p.name}")
        for raw_row in read_csv_any(p):
            row = normalize_row(raw_row)
            name = pick(row, "name")
            if not name:
                continue
            xy = coords(row, args.crs)
            if xy is None:
                drop_nocoord += 1
                continue

            # DM-07：行政区由空间连接生成，不信任 adname
            hit = next((c for c, g in geoms.items() if g.covers(Point(*xy))), None)
            if hit is None:
                drop_outside += 1
                continue

            key = (name, int(round(xy[0] * 2e4)), int(round(xy[1] * 2e4)))  # 约 5 m 去重
            if key in dup_key:
                drop_dup += 1
                continue
            dup_key.add(key)

            typecode = pick(row, "typecode")
            type_str = pick(row, "type")
            cat = classify_amap(typecode, type_str, name)

            base = {
                "FAC_CODE": "",             # T-012 按 区码-大类-中类-四位序号 分配
                "NAME": name,
                "NAME_RAW": name,
                "CAT_L3": "",
                "ADDRESS": pick(row, "address"),
                "DISTRICT_CODE": hit,
                "DISTRICT": oc.DISTRICTS[hit],
                "STREET_CODE": "",
                "STREET": "",
                "COMMUNITY": "",
                "LON": round(xy[0], 6),
                "LAT": round(xy[1], 6),
                "CAPACITY": "",
                "CAP_UNIT": "",
                "AREA": "",
                "LEVEL": "",
                "STATUS": "未知",
                "SRC_TYPE": "POI",
                "SRC_DETAIL": "高德开放平台 POI",
                "SRC_DATE": args.date,
                "CONFIDENCE": "中",
                "REMARK": f"amap_id={pick(row, 'id')}; typecode={typecode}; type={type_str}",
            }

            if cat is None:
                base["CAT_L1"] = typecode[:2]
                base["CAT_L2"] = ""
                unmapped.append(base)
                continue

            base["CAT_L1"], base["CAT_L2"] = cat
            kept.append(base)
            stats[hit][cat[1]] += 1

    if not kept:
        print("\n没有可入库设施：检查 --crs 是否设反，或 CSV 是否含三区范围。")
        print(f"剔除统计：区外 {drop_outside}，无坐标 {drop_nocoord}，重复 {drop_dup}")
        return 1

    # 输出
    for l1 in ("EDU", "MED", "CUL", "WEL", "COM"):
        subset = [r for r in kept if r["CAT_L1"] == l1]
        if subset:
            oc.write_csv(oc.DATA_RAW / f"amap_{l1}_{args.date}.csv", subset, FIELDS)
    if unmapped:
        oc.write_csv(oc.DATA_RAW / f"amap_unmapped_{args.date}.csv",
                     unmapped, FIELDS)

    stat_rows = []
    for code in oc.DISTRICTS:
        c = stats.get(code, Counter())
        stat_rows.append({
            "district_code": code,
            "district": oc.DISTRICTS[code],
            "total": sum(c.values()),
            **{k: c.get(k, 0) for k in sorted(oc.L2_NAME)},
        })
    oc.write_csv(oc.DATA_RAW / f"amap_stats_{args.date}.csv", stat_rows,
                 ["district_code", "district", "total"] + sorted(oc.L2_NAME))

    print(f"\n合计入库 {len(kept)} 条，未归类 {len(unmapped)} 条")
    print(f"剔除：三区外 {drop_outside}，无坐标 {drop_nocoord}，重复 {drop_dup}")
    for code in oc.DISTRICTS:
        c = stats.get(code, Counter())
        top = ", ".join(f"{k}×{v}" for k, v in c.most_common(6)) or "无"
        print(f"  {oc.DISTRICTS[code]}：{sum(c.values())} 条（{top}）")
    if not stats.get("420105"):
        print("  [提示] 汉阳区无数据，确认 CSV 是否覆盖该区。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
