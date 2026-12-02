#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""T-017 补充 · 三区步行路网图（OSMnx network_type='walk'）

背景
----
服务区分析原来只有一份 `study_area_drive.graphml`（机动车道）。`travelMode=WALK`
只是把速度换成 4.8 km/h，路网本身仍是车行道——人行道、步行街、天桥、楼梯、
小区内部路全都不在图上，步行服务区因此不可信。

本脚本补一份步行图，与车行图并存：
    data/road/study_area_walk.graphml

产出说明
--------
- 逐区 `graph_from_polygon(network_type='walk')` 后合并（三区边界共有的路口节点
  会被 nx.compose 自动合并，不会出现跨区断裂）；
- 保留 osmnx 原生属性：节点 `x/y`、边 `length/travel_time/geometry/highway`；
- 后端按 `travelMode` 选图，`travelTimeS` 在步行模式下不参与计算（按长度/速度算）。

用法
----
    ./.venv/Scripts/python.exe scripts/07_fetch_walk_graph.py
    ./.venv/Scripts/python.exe scripts/07_fetch_walk_graph.py --districts 420106
"""

from __future__ import annotations

import argparse
import sys
from collections import Counter

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)

import networkx as nx  # noqa: E402
import osmnx as ox  # noqa: E402

import osm_common as oc  # noqa: E402

OUT_PATH = oc.ROOT / "data" / "road" / "study_area_walk.graphml"

#: Overpass 端点轮询顺序。2026-12-02 实测：主站被 403、kumi/private.coffee 超时，
#: maps.mail.ru 正常返回 footway 数据，因此放到第一位。
MIRRORS = [
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    *oc.OVERPASS_MIRRORS,
]

#: 步行网里允许出现的 OSM highway 类型（仅用于打印分布，不参与过滤）
WALK_CLASSES = {
    "footway", "pedestrian", "steps", "path", "cycleway", "corridor",
    "living_street", "residential", "service", "unclassified", "track",
    "primary", "secondary", "tertiary", "trunk",
    "primary_link", "secondary_link", "tertiary_link", "trunk_link",
    "motorway", "motorway_link", "road",
}


def fetch_district_walk(adcode: str):
    geom = oc.fetch_district_geometry(adcode)
    last_error = None
    # Overpass 会限流/封 UA：主站 403 时依次换镜像，全部失败才放弃这个区
    for mirror in MIRRORS:
        ox.settings.overpass_url = mirror
        print(f"  [graph] {oc.DISTRICTS[adcode]} network_type=walk via {mirror.split('/')[2]}")
        try:
            g = ox.graph_from_polygon(geom, network_type="walk", simplify=True, truncate_by_edge=True)
        except Exception as exc:  # noqa: BLE001
            last_error = exc
            print(f"  [retry] {mirror.split('/')[2]} 失败：{type(exc).__name__} {str(exc)[:120]}")
            continue
        # 步行模式后端按"边长 / 步行速度"算时间，不读 travel_time，这里不额外补该属性
        print(f"  [stat] {oc.DISTRICTS[adcode]} 节点 {g.number_of_nodes()} / 边 {g.number_of_edges()}")
        return g
    raise last_error if last_error else RuntimeError(f"{adcode} 抓取失败")


def main() -> int:
    ap = argparse.ArgumentParser(description="抓取三区步行路网并导出 GraphML")
    ap.add_argument("--districts", default="all")
    ap.add_argument("--append", action="store_true",
                    help="与已存在的 study_area_walk.graphml 合并（补齐某个失败区时用）")
    args = ap.parse_args()

    # 默认按 SPEC B-05 的研究区三区（青山/武昌/汉阳），不是 osm_common 的全部区码
    codes = list(oc.STUDY_DISTRICTS) if args.districts == "all" else [c.strip() for c in args.districts.split(",")]
    bad = [c for c in codes if c not in oc.DISTRICTS]
    if bad:
        print(f"区码非法：{bad}")
        return 2

    ox.settings.use_cache = True
    ox.settings.cache_folder = str(oc.DATA_CACHE / "osmnx")
    ox.settings.requests_timeout = 240
    ox.settings.log_console = True
    # 默认 UA 会被 Overpass 主站 403，换成项目可识别 UA（与 osm_common.HEADERS 一致）
    ox.settings.http_user_agent = "GisCourseProject/1.0 (Wuhan GIS coursework)"
    ox.settings.http_referer = "https://www.openstreetmap.org/"
    # 关掉限速探针：部分镜像没有 /status 端点，osmnx 会误判后 sleep 60s
    ox.settings.overpass_rate_limit = False
    ox.settings.overpass_url = MIRRORS[0]

    graphs = []
    for code in codes:
        try:
            graphs.append(fetch_district_walk(code))
        except Exception as exc:  # noqa: BLE001
            print(f"  [fail] {oc.DISTRICTS[code]}：{type(exc).__name__} {exc}")

    if not graphs:
        print("\n未取到任何步行网，多半是 Overpass 限流；osmnx 已缓存的区重跑不会重复下载。")
        return 1

    if args.append and OUT_PATH.is_file():
        print(f"读入已有步行图用于合并：{OUT_PATH.name}")
        graphs.insert(0, ox.load_graphml(OUT_PATH))

    g = graphs[0] if len(graphs) == 1 else nx.compose_all(graphs)

    # 统计 highway 分布，确认真的含步行道
    c = Counter()
    total_len = 0.0
    for *_, d in g.edges(keys=True, data=True):
        hw = d.get("highway")
        if isinstance(hw, list):
            hw = hw[0] if hw else None
        c[str(hw)] += 1
        total_len += float(d.get("length") or 0)

    print(f"\n合并后：节点 {g.number_of_nodes()} / 边 {g.number_of_edges()} / 总长 {total_len / 1000:.1f} km")
    for k, n in c.most_common(12):
        print(f"  {k:16s}{n}")
    walk_only = sum(n for k, n in c.items() if k in {"footway", "pedestrian", "steps", "path", "cycleway", "corridor"})
    print(f"其中步行专用/人行设施：{walk_only} 条")

    OUT_PATH.parent.mkdir(parents=True, exist_ok=True)
    ox.save_graphml(g, OUT_PATH)
    print(f"\n已写出 {OUT_PATH}（{OUT_PATH.stat().st_size / 1024 / 1024:.1f} MB）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
