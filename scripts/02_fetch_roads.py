#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""T-017 前置 · 三区路网抓取（OpenStreetMap / osmnx）

用法
----
    python scripts/02_fetch_roads.py                  # 三区全部
    python scripts/02_fetch_roads.py --districts 420106 --network drive
    python scripts/02_fetch_roads.py --keep-minor     # 保留 service/track/path

产出（`data/raw/`）
------------------
    roads_<date>.csv            三区合并路网
    roads_<adcode>_<date>.csv   分区路网
    road_stats_<date>.csv       分区 × 道路等级统计

字段严格对齐 `SPEC/02-data-model.md` §3.4 `ROAD` 图层契约：
ROAD_ID / ROAD_NAME / ROAD_CLASS / LENGTH_M / WALK_SPEED / DRIVE_SPEED / ONE_WAY，
另附 `osm_way_id`、`u`、`v`、`wkt` 便于在 MapGIS 中建拓扑（T-017 用 u/v 做端点匹配）。
几何为 WGS84 经纬度 WKT (LINESTRING)，坐标系与 CGCS2000 厘米级一致，无需转换。

道路等级映射（ROAD_CLASS 只允许四个取值）
------------------------------------------
    主干道 ← motorway / trunk / primary（含 _link）
    次干道 ← secondary / tertiary（含 _link）
    支路   ← residential / unclassified / living_street / road / service
    步行道 ← pedestrian / footway / cycleway / path / steps / track

速度赋值完全按 `02-data-model.md` §3.4：主干道 40、次干道 30、支路 20 km/h；
步行速度统一 75 m/min；步行道车行速度记 0（车辆不可通行）。
"""

from __future__ import annotations

import argparse
import sys
from collections import Counter
from datetime import date

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace",
                           line_buffering=True)

import osmnx as ox  # noqa: E402
from shapely.geometry import LineString  # noqa: E402

import osm_common as oc  # noqa: E402

#: 道路等级映射：OSM highway 值 → ROAD_CLASS
CLASS_MAP: dict[str, str] = {
    "motorway": "主干道", "motorway_link": "主干道",
    "trunk": "主干道", "trunk_link": "主干道",
    "primary": "主干道", "primary_link": "主干道",
    "secondary": "次干道", "secondary_link": "次干道",
    "tertiary": "次干道", "tertiary_link": "次干道",
    "residential": "支路", "unclassified": "支路",
    "living_street": "支路", "road": "支路", "service": "支路",
    "pedestrian": "步行道", "footway": "步行道", "cycleway": "步行道",
    "path": "步行道", "steps": "步行道", "track": "步行道",
}

#: 默认剔除的低价值要素：停车场通道、田埂、小径会把记录数抬到十万级
MINOR = {"service", "track", "path"}

DRIVE_SPEED = {"主干道": 40, "次干道": 30, "支路": 20, "步行道": 0}
WALK_SPEED = 75

FIELDS = [
    "ROAD_ID", "ROAD_NAME", "ROAD_CLASS", "LENGTH_M",
    "WALK_SPEED", "DRIVE_SPEED", "ONE_WAY",
    "district_code", "district", "osm_way_id", "u", "v", "wkt",
]


def _first(value):
    """OSM 属性常为 list（同一段路合并了多个 way），取首值。"""
    if isinstance(value, (list, tuple)):
        return value[0] if value else None
    return value


def fetch_district_roads(adcode: str, network: str, keep_minor: bool) -> list[dict]:
    geom = oc.fetch_district_geometry(adcode)
    print(f"  [graph] osmnx 建图 network_type={network}")
    g = ox.graph_from_polygon(geom, network_type=network,
                              simplify=True, truncate_by_edge=True)
    edges = ox.graph_to_gdfs(g, nodes=False, edges=True)
    print(f"  [graph] 原始边 {len(edges)} 条")

    rows: list[dict] = []
    skipped = Counter()
    for (u, v, key), e in edges.iterrows():
        hw = _first(e.get("highway"))
        if hw is None or hw not in CLASS_MAP:
            skipped[str(hw)] += 1
            continue
        if not keep_minor and hw in MINOR:
            skipped[hw] += 1
            continue

        road_class = CLASS_MAP[hw]
        line = e.get("geometry")
        if line is None:                      # 简化后的直线边无 geometry
            line = LineString([(g.nodes[u]["x"], g.nodes[u]["y"]),
                               (g.nodes[v]["x"], g.nodes[v]["y"])])

        length = e.get("length")
        if length is None:
            length = LineString([(g.nodes[u]["x"], g.nodes[u]["y"]),
                                 (g.nodes[v]["x"], g.nodes[v]["y"])]).length * 111000

        rows.append({
            "ROAD_NAME": (_first(e.get("name")) or "").strip(),
            "ROAD_CLASS": road_class,
            "LENGTH_M": round(float(length), 1),
            "WALK_SPEED": WALK_SPEED,
            "DRIVE_SPEED": DRIVE_SPEED[road_class],
            "ONE_WAY": 1 if bool(e.get("oneway", False)) else 0,
            "district_code": adcode,
            "district": oc.DISTRICTS[adcode],
            "osm_way_id": _first(e.get("osmid")),
            "u": u,
            "v": v,
            "wkt": line.wkt,
        })

    if skipped:
        top = ", ".join(f"{k}×{n}" for k, n in skipped.most_common(6))
        print(f"  [filter] 剔除 {sum(skipped.values())} 条：{top}")

    cnt = Counter(r["ROAD_CLASS"] for r in rows)
    total_km = sum(r["LENGTH_M"] for r in rows) / 1000
    print(f"  [stat] {oc.DISTRICTS[adcode]} {len(rows)} 条 / {total_km:.1f} km "
          f"({dict(cnt)})")
    return rows


def main() -> int:
    ap = argparse.ArgumentParser(description="抓取三区路网（OSM）")
    ap.add_argument("--districts", default="all")
    ap.add_argument("--date", default=date.today().isoformat())
    ap.add_argument("--network", default="all",
                    choices=["all", "drive", "drive_service", "walk", "bike"],
                    help="all=含步道，drive=仅车行（默认 all）")
    ap.add_argument("--keep-minor", action="store_true",
                    help="保留 service/track/path（记录数会显著增加）")
    args = ap.parse_args()

    codes = (list(oc.DISTRICTS) if args.districts == "all"
             else [c.strip() for c in args.districts.split(",")])
    bad = [c for c in codes if c not in oc.DISTRICTS]
    if bad:
        print(f"区码非法：{bad}")
        return 2

    ox.settings.use_cache = True
    ox.settings.cache_folder = str(oc.DATA_CACHE / "osmnx")
    ox.settings.requests_timeout = 180
    ox.settings.log_console = True
    ox.settings.overpass_url = oc.OVERPASS_MIRRORS[0]

    print(f"===== 路网抓取 | {args.date} | {len(codes)} 个区 | {args.network} =====")
    all_rows: list[dict] = []
    stats: list[dict] = []

    for code in codes:
        try:
            rows = fetch_district_roads(code, args.network, args.keep_minor)
        except Exception as exc:                            # noqa: BLE001
            print(f"  [fail] {oc.DISTRICTS[code]}：{type(exc).__name__} {exc}")
            continue
        for i, r in enumerate(rows, 1):
            r["ROAD_ID"] = len(all_rows) + i
        all_rows += rows
        c = Counter(r["ROAD_CLASS"] for r in rows)
        stats.append({
            "district_code": code,
            "district": oc.DISTRICTS[code],
            "total": len(rows),
            "length_km": round(sum(r["LENGTH_M"] for r in rows) / 1000, 2),
            **{k: c.get(k, 0) for k in ("主干道", "次干道", "支路", "步行道")},
        })
        oc.write_csv(oc.DATA_RAW / f"roads_{code}_{args.date}.csv", rows, FIELDS)

    if not all_rows:
        print("\n未取到任何路网，多半是 Overpass 限流。稍后重跑即可，"
              "osmnx 已缓存的区不会重复下载。")
        return 1

    oc.write_csv(oc.DATA_RAW / f"roads_{args.date}.csv", all_rows, FIELDS)
    oc.write_csv(oc.DATA_RAW / f"road_stats_{args.date}.csv", stats,
                 ["district_code", "district", "total", "length_km",
                  "主干道", "次干道", "支路", "步行道"])

    print(f"\n合计 {len(all_rows)} 条路网边，"
          f"{sum(r['LENGTH_M'] for r in all_rows) / 1000:.1f} km。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
