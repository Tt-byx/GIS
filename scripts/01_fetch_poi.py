#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""T-010 · 五类公共服务设施 POI 抓取（OpenStreetMap / Overpass）

用法
----
    python scripts/01_fetch_poi.py                 # 抓三区全部
    python scripts/01_fetch_poi.py --districts 420111
    python scripts/01_fetch_poi.py --date 2026-11-17

产出（`data/raw/`）
------------------
    poi_EDU_<date>.csv  教育设施
    poi_MED_<date>.csv  医疗卫生
    poi_CUL_<date>.csv  文化体育
    poi_WEL_<date>.csv  社会福利
    poi_COM_<date>.csv  社区服务
    poi_unmapped_<date>.csv  命中标签但无法归入 25 中类的要素（人工复核用）
    district_boundary_<date>.geojson  三区边界面（DISTRICT 图层数据源）

与 SPEC 的偏差（须在变更登记中记录）
------------------------------------
T-010 原文要求「按 0.01°×0.01° 网格抓取」。该约束是针对**高德 POI 接口**
（单次 25 条上限、需分页 + 网格切分）写的。本项目改用 Overpass，
一次可返回整个行政区，无需网格化：洪山区 570 km² 按 0.01° 切约 570 格，
会产生 570 次请求且极易触发限流，既不必要也不礼貌。故改为
**一区一查询**，日志按「区 × 大类」记录条数，等价满足可追溯性要求。
"""

from __future__ import annotations

import argparse
import json
import sys
from datetime import date
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace",
                           line_buffering=True)

from shapely.geometry import Point, mapping  # noqa: E402

import osm_common as oc  # noqa: E402

FIELDS = [
    "osm_type", "osm_id", "name", "cat_l1", "cat_l2", "cat_l2_name",
    "lon", "lat", "district_code", "district",
    "address", "operator", "status", "src_type", "src_detail", "src_date", "tags",
]


def build_query(south: float, west: float, north: float, east: float,
                timeout: int = 300) -> str:
    bbox = f"{south},{west},{north},{east}"
    body = "\n  ".join(f"nwr{f}({bbox});" for f in oc.POI_TAG_FILTERS)
    return f"[out:json][timeout:{timeout}];\n(\n  {body}\n);\nout center tags;"


def fetch_district(adcode: str, run_date: str) -> tuple[list[dict], list[dict]]:
    """抓一个区，返回 (已归类要素, 未归类要素)。"""
    geom = oc.fetch_district_geometry(adcode)
    south, west, north, east = oc.bbox_of(geom)

    print(f"  [query] 抓取 POI，bbox={south:.4f},{west:.4f},{north:.4f},{east:.4f}")
    data = oc.run_overpass(
        build_query(south, west, north, east),
        cache_key=f"poi_{adcode}_{run_date}",
        timeout=240,
        budget=900,
    )

    kept: list[dict] = []
    unmapped: list[dict] = []
    seen: list[tuple[str, float, float]] = []
    stats: dict[str, int] = {}

    for el in data.get("elements", []):
        tags = el.get("tags") or {}
        name = (tags.get("name") or tags.get("name:zh") or "").strip()

        # 无名称的要素对「按名称查询」无用，且无法建 FAC_CODE 名称段
        if not name:
            continue

        if el.get("type") == "node":
            lon, lat = el.get("lon"), el.get("lat")
        else:
            c = el.get("center") or {}
            lon, lat = c.get("lon"), c.get("lat")
        if lon is None or lat is None:
            continue

        # 边界视差会让 relation 的 bbox 溢出到邻区，必须用面裁剪
        if not geom.covers(Point(lon, lat)):
            continue

        # 同名 30 m 内去重（同一设施常被画成 node + way 两份）
        dup = any(name == n and oc.haversine_m(lon, lat, x, y) < 30
                  for n, x, y in seen)
        if dup:
            continue
        seen.append((name, lon, lat))

        addr = tags.get("addr:full") or " ".join(
            v for v in [
                tags.get("addr:province"), tags.get("addr:city"),
                tags.get("addr:district"), tags.get("addr:street"),
                tags.get("addr:housenumber"),
            ] if v
        )

        row = {
            "osm_type": el["type"],
            "osm_id": el["id"],
            "name": name,
            "lon": round(lon, 6),
            "lat": round(lat, 6),
            "district_code": adcode,
            "district": oc.DISTRICTS[adcode],
            "address": addr,
            "operator": tags.get("operator", ""),
            "status": "未知",          # OSM 无可靠营业状态，留待 T-013 补全
            "src_type": "POI",         # 对齐 02-data-model.md SRC_TYPE 取值
            "src_detail": "OpenStreetMap (ODbL) / Overpass",
            "src_date": run_date,
            "tags": json.dumps(tags, ensure_ascii=False, sort_keys=True),
        }

        cat = oc.classify(tags)
        if cat is None:
            row["cat_l1"] = tags.get("amenity") or tags.get("leisure") or ""
            unmapped.append(row)
            continue

        row["cat_l1"], row["cat_l2"] = cat
        row["cat_l2_name"] = oc.L2_NAME[cat[1]]
        kept.append(row)
        stats[cat[1]] = stats.get(cat[1], 0) + 1

    print(f"  [stat] {oc.DISTRICTS[adcode]} 归类 {len(kept)} 条，"
          f"未归类 {len(unmapped)} 条")
    for k in sorted(stats):
        print(f"         {k:4s} {oc.L2_NAME[k]:12s} {stats[k]:5d}")

    return kept, unmapped


def main() -> int:
    ap = argparse.ArgumentParser(description="抓取三区五类设施 POI（OSM）")
    ap.add_argument("--districts", default="all",
                    help="逗号分隔的区码，或 all（默认）")
    ap.add_argument("--date", default=date.today().isoformat(),
                    help="采集日期，默认今天，用于文件名与 SRC_DATE")
    args = ap.parse_args()

    codes = (list(oc.DISTRICTS) if args.districts == "all"
             else [c.strip() for c in args.districts.split(",")])
    bad = [c for c in codes if c not in oc.DISTRICTS]
    if bad:
        print(f"区码非法：{bad}；只允许 {list(oc.DISTRICTS)}")
        return 2

    print(f"===== T-010 POI 抓取 | {args.date} | {len(codes)} 个区 =====")
    all_rows: list[dict] = []
    all_unmapped: list[dict] = []
    boundaries = []

    for code in codes:
        try:
            kept, unmapped = fetch_district(code, args.date)
        except Exception as exc:                            # noqa: BLE001
            print(f"  [fail] {oc.DISTRICTS[code]}：{exc}")
            continue
        all_rows += kept
        all_unmapped += unmapped
        boundaries.append({
            "type": "Feature",
            "properties": {
                "DIST_CODE": code,
                "DIST_NAME": oc.DISTRICTS[code],
            },
            "geometry": mapping(oc.fetch_district_geometry(code)),
        })
        # 每抓完一个区就落盘，避免后面失败导致前面白抓
        _dump(all_rows, all_unmapped, args.date)

    if not all_rows:
        print("\n没有抓到任何数据，检查网络或改日重试（缓存已保留）。")
        return 1

    _dump(all_rows, all_unmapped, args.date)

    gj = Path(oc.DATA_RAW) / f"district_boundary_{args.date}.geojson"
    gj.parent.mkdir(parents=True, exist_ok=True)
    gj.write_text(json.dumps({"type": "FeatureCollection", "features": boundaries},
                             ensure_ascii=False), encoding="utf-8")
    print(f"  -> {gj.relative_to(oc.ROOT)}  {len(boundaries)} 个面")

    print(f"\n合计 {len(all_rows)} 条设施，未归类 {len(all_unmapped)} 条。")
    return 0


def _dump(rows: list[dict], unmapped: list[dict], run_date: str) -> None:
    for cat_l1 in ("EDU", "MED", "CUL", "WEL", "COM"):
        subset = [r for r in rows if r["cat_l1"] == cat_l1]
        if subset:
            oc.write_csv(oc.DATA_RAW / f"poi_{cat_l1}_{run_date}.csv", subset, FIELDS)
    if unmapped:
        oc.write_csv(oc.DATA_RAW / f"poi_unmapped_{run_date}.csv",
                     unmapped, FIELDS)


if __name__ == "__main__":
    raise SystemExit(main())
