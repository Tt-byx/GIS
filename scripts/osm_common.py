#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""公共模块：区界获取、Overpass 客户端、设施分类映射、CSV 输出。

设计要点
--------
1. 全部坐标统一为 **WGS84 经纬度**（EPSG:4326）。OSM 原生即 WGS84；
   CGCS2000 与 WGS84 为厘米级差异，`02-data-model.md` 要求的 CGCS2000
   无需七参数转换，T-011 清洗阶段保持数值不变即可（须在《数据说明》注明）。
2. 区界面**默认取阿里 DataV**（国内直连、约 1 s 返回），并用标准算法把
   GCJ-02 反算回 WGS84（残差 < 2 m）。OSM 行政边界 relation 带全量几何，
   `out geom` 在公共实例排队时几乎拿不到，仅作兜底。
   ⚠️ 正式交付的 `DISTRICT` 图层仍应换成天地图/MapGIS 官方区界，以符合
   `G-09` 的地图合规要求；DataV 版仅供开发期空间连接使用。
3. Overpass 公共实例高峰期会返回 502（队列满），实现
   镜像轮换 + 指数退避 + 磁盘缓存，脚本可中断续跑。
4. 设施分类严格对齐 `02-data-model.md` §5 的 25 个中类字典，不做字典外
   臆造编码；无法归类的要素单独落 `poi_unmapped_*.csv` 供人工复核。
"""

from __future__ import annotations

import csv
import json
import math
import time
from datetime import date
from functools import lru_cache
from pathlib import Path

import requests
from pyproj import Geod
from shapely.geometry import LineString, MultiPolygon, Point, Polygon, shape
from shapely.ops import linemerge, polygonize, transform as shp_transform, unary_union

# ---------------------------------------------------------------- 路径与常量

ROOT = Path(__file__).resolve().parents[1]
DATA_RAW = ROOT / "data" / "raw"
DATA_CACHE = ROOT / "data" / "cache"

#: 研究区固定三区（`B-05`），MUST NOT 增删
DISTRICTS: dict[str, str] = {
    "420107": "青山区",
    "420106": "武昌区",
    "420105": "汉阳区",
    # 2026-11-18 前的旧研究区（SPEC B-05 已改为青山），保留以便重跑历史数据/比对
    "420111": "洪山区",
}

#: SPEC B-05 规定的研究区三区（新脚本应以此为默认，而不是 list(DISTRICTS)）
STUDY_DISTRICTS: list[str] = ["420107", "420106", "420105"]

#: 面积参考值（km²），仅用于校验取回的边界是否明显错位
EXPECTED_KM2: dict[str, float] = {"420107": 96.0, "420106": 82.0, "420105": 111.0, "420111": 570.0}

#: Overpass 镜像，按顺序尝试。实测（2026-11）国内网络下 kumi / private.coffee
#: 无法建连，主站虽常返回 502 但重试后可用，因此主站排第一。
OVERPASS_MIRRORS: list[str] = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
]

#: 必须带可识别 UA，否则主站直接 406
HEADERS = {"User-Agent": "GisCourseProject/1.0 (Wuhan GIS coursework)"}

_GEOD = Geod(ellps="WGS84")


# ---------------------------------------------------------------- Overpass

def run_overpass(query: str, *, cache_key: str | None = None,
                 timeout: int = 150, rounds: int = 5,
                 budget: int = 900) -> dict:
    """执行 Overpass QL，带磁盘缓存与指数退避。

    budget 为总时间预算（秒），防止镜像全挂时无限空转。
    """
    DATA_CACHE.mkdir(parents=True, exist_ok=True)
    if cache_key:
        cp = DATA_CACHE / f"{cache_key}.json"
        if cp.exists() and cp.stat().st_size > 0:
            print(f"  [cache] 命中 {cp.name}")
            return json.loads(cp.read_text(encoding="utf-8"))

    deadline = time.time() + budget
    delay = 8
    for rnd in range(1, rounds + 1):
        for url in OVERPASS_MIRRORS:
            if time.time() > deadline:
                raise RuntimeError(
                    f"Overpass 超出总预算 {budget}s，已放弃本轮抓取。\n"
                    "稍后重跑即可，磁盘缓存会跳过已完成的区。")
            host = url.split("/")[2]
            t0 = time.time()
            try:
                r = requests.post(url, data={"data": query},
                                  headers=HEADERS,
                                  timeout=(10, timeout))  # 连接 10s，读按需
                body = r.text.lstrip()
                if r.status_code == 200 and body[:1] == "{":
                    data = r.json()
                    n = len(data.get("elements", []))
                    print(f"  [ok] {host} {time.time() - t0:.1f}s 元素 {n}")
                    if cache_key:
                        (DATA_CACHE / f"{cache_key}.json").write_text(
                            json.dumps(data, ensure_ascii=False), encoding="utf-8")
                    return data
                first = body.splitlines()[0][:60] if body else "空响应"
                print(f"  [warn] {host} HTTP {r.status_code} ({first})")
            except Exception as exc:                       # noqa: BLE001
                print(f"  [warn] {host} {type(exc).__name__} "
                      f"{time.time() - t0:.1f}s")
        if rnd < rounds:
            print(f"  [retry] 第 {rnd} 轮全部失败，{delay}s 后重试")
            time.sleep(delay)
            delay = min(delay * 2, 180)

    raise RuntimeError(
        "Overpass 全部镜像在重试后仍不可用。\n"
        "可选处置：1) 稍后重跑（磁盘缓存已保留，已完成的区不会重复请求）；"
        "2) 自建 Overpass 实例；3) 用 Geofabrik 的 china-latest.osm.pbf 离线建图。"
    )


# ---------------------------------------------------------------- 坐标与几何

def geodesic_area_km2(geom) -> float:
    """WGS84 椭球上的真实面积（km²），比 Plane 的 deg² 换算可靠。"""
    area, _ = _GEOD.geometry_area_perimeter(geom)
    return abs(area) / 1e6


def gcj02_to_wgs84(lon: float, lat: float) -> tuple[float, float]:
    """GCJ-02（火星坐标）→ WGS84。高德系数据必须过这一步，
    否则整体东移约 500 m、南北偏约 200 m。标准算法残差 < 2 m。"""
    a = 6378245.0
    ee = 0.00669342162296594323

    def _tf_lat(x: float, y: float) -> float:
        ret = (-100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y
               + 0.1 * x * y + 0.2 * math.sqrt(abs(x)))
        ret += (20.0 * math.sin(6.0 * x * math.pi)
                + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
        ret += (20.0 * math.sin(y * math.pi)
                + 40.0 * math.sin(y / 3.0 * math.pi)) * 2.0 / 3.0
        ret += (160.0 * math.sin(y / 12.0 * math.pi)
                + 320 * math.sin(y * math.pi / 30.0)) * 2.0 / 3.0
        return ret

    def _tf_lon(x: float, y: float) -> float:
        ret = (300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y
               + 0.1 * math.sqrt(abs(x)))
        ret += (20.0 * math.sin(6.0 * x * math.pi)
                + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
        ret += (20.0 * math.sin(x * math.pi)
                + 40.0 * math.sin(x / 3.0 * math.pi)) * 2.0 / 3.0
        ret += (150.0 * math.sin(x / 12.0 * math.pi)
                + 300.0 * math.sin(x / 30.0 * math.pi)) * 2.0 / 3.0
        return ret

    dlat = _tf_lat(lon - 105.0, lat - 35.0)
    dlon = _tf_lon(lon - 105.0, lat - 35.0)
    rad = math.radians(lat)
    magic = 1 - ee * math.sin(rad) ** 2
    sqrt_magic = math.sqrt(magic)
    dlat = (dlat * 180.0) / ((a * (1 - ee)) / (magic * sqrt_magic) * math.pi)
    dlon = (dlon * 180.0) / (a / sqrt_magic * math.cos(rad) * math.pi)
    return lon - dlon, lat - dlat


def _assemble(members: list[dict], roles: set[str]) -> Polygon | MultiPolygon | None:
    """把 relation 的成员 way 拼成面（OSM 兜底路径用）。

    行政边界的 outer 环由多段 way 首尾相接构成，直接 polygonize 不成面，
    必须先 line_merge 再 polygonize。
    """
    lines = []
    for m in members:
        if m.get("type") != "way" or m.get("role") not in roles:
            continue
        pts = [(p["lon"], p["lat"]) for p in (m.get("geometry") or [])
               if "lon" in p]
        if len(pts) >= 2:
            lines.append(LineString(pts))
    if not lines:
        return None

    try:
        polys = list(polygonize(linemerge(unary_union(lines))))
    except Exception:                                       # noqa: BLE001
        polys = []
    if not polys:
        return unary_union(lines).buffer(0.0008)             # 环未闭合时兜底

    polys.sort(key=lambda p: p.area, reverse=True)
    keep = [p for p in polys if p.area > 0.02]               # 丢掉飞地碎片
    return unary_union(keep or [polys[0]])


def _from_datav(adcode: str) -> Polygon | MultiPolygon:
    """阿里 DataV 区界（GCJ-02）→ WGS84。国内直连，约 1 s。"""
    url = f"https://geo.datav.aliyun.com/areas_v3/bound/{adcode}.json"
    gj = requests.get(url, headers=HEADERS, timeout=30).json()
    geom = shape(gj["features"][0]["geometry"])
    return shp_transform(lambda x, y, z=None: gcj02_to_wgs84(x, y), geom)


def _from_osm(adcode: str) -> Polygon | MultiPolygon:
    """OSM 行政边界 relation（WGS84）。几何量大，公共实例排队时易失败。"""
    name = DISTRICTS[adcode]
    q = (f'[out:json][timeout:120];\n'
         f'rel["boundary"="administrative"]["admin_level"="6"]["name"="{name}"];\n'
         f'out geom;')
    data = run_overpass(q, cache_key=f"boundary_{adcode}", timeout=130, rounds=2)
    rels = [e for e in data.get("elements", []) if e.get("type") == "relation"]
    if not rels:
        raise RuntimeError("OSM 未找到该区 relation")
    rel = max(rels, key=lambda e: len(e.get("members", [])))
    outer = _assemble(rel["members"], {"outer", ""})
    inner = _assemble(rel["members"], {"inner"})
    if outer is None:
        raise RuntimeError("OSM 边界拼面失败")
    return outer.difference(inner) if inner is not None else outer


@lru_cache(maxsize=8)
def fetch_district_geometry(adcode: str) -> Polygon | MultiPolygon:
    """取某区行政边界面（WGS84）。

    顺序：本地几何缓存 → DataV → OSM relation。
    面积与 `02-data-model.md` 的量级偏差超过 2 倍则视为异常，自动换源。
    """
    DATA_CACHE.mkdir(parents=True, exist_ok=True)
    name = DISTRICTS[adcode]
    cp = DATA_CACHE / f"geom_{adcode}.wkt"
    expect = EXPECTED_KM2[adcode]

    if cp.exists():
        from shapely import wkt
        geom = wkt.loads(cp.read_text(encoding="utf-8"))
        print(f"[区界] {name}（{adcode}）缓存命中 {geodesic_area_km2(geom):.0f} km²")
        return geom

    print(f"[区界] {name}（{adcode}）")
    for source, loader in (("DataV", _from_datav), ("OSM", _from_osm)):
        try:
            geom = loader(adcode)
        except Exception as exc:                            # noqa: BLE001
            print(f"  [warn] {source} 失败：{type(exc).__name__} {exc}")
            continue
        area = geodesic_area_km2(geom)
        if not (expect / 2 < area < expect * 2):
            print(f"  [warn] {source} 面积 {area:.0f} km² 与参考 {expect:.0f} 偏差过大")
            continue
        print(f"  [ok] {source} 面积 {area:.0f} km²")
        cp.write_text(geom.wkt, encoding="utf-8")
        return geom

    raise RuntimeError(f"{name} 边界获取失败：DataV 与 OSM 均不可用")


# ---------------------------------------------------------------- 分类映射

#: OSM 标签 → 25 个中类。顺序即优先级，先命中先归类。
#: 名称正则按"越具体越靠前"排列，避免"社区卫生服务中心"被当成普通医院。
#: 高校（大学/学院）不在字典内，会落 unmapped 表，属预期行为。
def classify(tags: dict) -> tuple[str, str] | None:
    """返回 (CAT_L1, CAT_L2)；无法归类返回 None。"""
    name = (tags.get("name") or tags.get("name:zh") or "").strip()
    amenity = tags.get("amenity", "")
    leisure = tags.get("leisure", "")
    tourism = tags.get("tourism", "")
    social = tags.get("social_facility", "")
    healthcare = tags.get("healthcare", "")

    def has(*kw: str) -> bool:
        return any(k in name for k in kw)

    # ---- 教育设施 EDU
    if amenity == "kindergarten":
        return "EDU", "KIN"
    if amenity in ("school", "college", "university"):
        if has("幼儿园", "幼稚园", "幼教"):
            return "EDU", "KIN"
        if amenity == "school":
            if has("小学", "附小", "实验小学"):
                return "EDU", "PRI"
            if has("初中", "初级中学", "九年一贯"):
                return "EDU", "JUN"
            if has("高中", "高级中学"):
                return "EDU", "SEN"
            if has("职业", "技工", "中专", "卫校"):
                return "EDU", "VOC"
            isced = tags.get("isced:level", "")
            if isced == "1":
                return "EDU", "PRI"
            if isced == "2":
                return "EDU", "JUN"
            if isced == "3":
                return "EDU", "SEN"
            if has("中学"):
                return "EDU", "JUN"
        return None                                          # 高校等字典外

    # ---- 医疗卫生 MED
    if amenity == "hospital" or healthcare == "hospital":
        if has("中医", "中西医"):
            return "MED", "HTM"
        if has("专科", "口腔", "眼科", "妇幼", "妇产", "儿童", "肿瘤",
               "骨科", "精神", "传染", "康复医院", "心血管", "皮肤病"):
            return "MED", "HSP"
        return "MED", "HGE"
    if amenity in ("clinic", "doctors") or healthcare == "clinic":
        if has("社区卫生服务中心"):
            return "MED", "CHC"
        if has("社区卫生服务站"):
            return "MED", "CHS"
        if has("社区卫生服务"):
            return "MED", "CHC"
        if has("卫生服务站"):
            return "MED", "CHS"
        return "MED", "CLN"

    # ---- 文化体育 CUL
    if amenity == "library":
        return "CUL", "LIB"
    if tourism == "museum":
        return "CUL", "MUS"
    if amenity == "arts_centre" or has("文化馆", "文化站", "文化中心"):
        return "CUL", "CCC"
    if leisure in ("stadium", "sports_centre"):
        return "CUL", "STD"
    if leisure == "fitness_centre" or has("全民健身"):
        return "CUL", "FIT"
    if leisure == "park":
        return "CUL", "PRK"

    # ---- 社会福利 WEL
    if amenity in ("social_facility", "nursing_home") or social:
        if has("儿童福利", "孤儿"):
            return "WEL", "CHW"
        if has("日间照料", "日照中心", "托老"):
            return "WEL", "DAY"
        if has("养护院", "护理院", "护养"):
            return "WEL", "CAR"
        if has("残疾", "康复中心", "助残"):
            return "WEL", "DIS"
        if has("养老", "敬老", "老年公寓", "福利院", "颐养"):
            return "WEL", "NUR"
        if social == "group_home":
            return "WEL", "NUR"
        if social == "assisted_living":
            return "WEL", "CAR"
        return None

    # ---- 社区服务 COM
    if amenity == "police":
        return "COM", "POL"
    if amenity == "community_centre":
        if has("服务站", "党群"):
            return "COM", "STA"
        return "COM", "SVC"

    return None


#: 中类中文名，写 CSV 时补一列便于人工核对
L2_NAME: dict[str, str] = {
    "KIN": "幼儿园", "PRI": "小学", "JUN": "初中", "SEN": "高中", "VOC": "中等职业学校",
    "HGE": "综合医院", "HSP": "专科医院", "HTM": "中医医院", "CHC": "社区卫生服务中心",
    "CHS": "社区卫生服务站", "CLN": "门诊部",
    "LIB": "图书馆", "MUS": "博物馆", "CCC": "文化馆（站）", "STD": "体育场馆",
    "FIT": "全民健身中心", "PRK": "城市公园",
    "NUR": "养老院", "CAR": "老年养护院", "DAY": "日间照料中心",
    "DIS": "残疾人服务设施", "CHW": "儿童福利院",
    "SVC": "社区服务中心（街道级）", "STA": "社区服务站", "POL": "派出所",
}

#: POI 抓取时一次性拉取的宽口径标签组，再在本地细分中类
POI_TAG_FILTERS: list[str] = [
    '["amenity"~"^(kindergarten|school|college|university|hospital|clinic|doctors|'
    'library|arts_centre|community_centre|social_facility|nursing_home|police|childcare)$"]',
    '["tourism"="museum"]',
    '["leisure"~"^(park|stadium|sports_centre|fitness_centre)$"]',
    '["healthcare"~"^(hospital|clinic|centre|nursing)$"]',
]


# ---------------------------------------------------------------- 输出

def write_csv(path: Path, rows: list[dict], fields: list[str]) -> Path:
    """写 CSV。编码用 utf-8-sig，双击 Excel 打开中文不乱码。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=fields, extrasaction="ignore")
        w.writeheader()
        w.writerows(rows)
    print(f"  -> {path.relative_to(ROOT)}  {len(rows)} 行")
    return path


def haversine_m(lon1: float, lat1: float, lon2: float, lat2: float) -> float:
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(a))


def bbox_of(geom) -> tuple[float, float, float, float]:
    """返回 (south, west, north, east)，Overpass 用的顺序。"""
    minx, miny, maxx, maxy = geom.bounds
    return miny, minx, maxy, maxx
