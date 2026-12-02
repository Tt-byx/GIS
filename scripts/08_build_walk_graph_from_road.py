#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 ROAD 图层构造步行路网图（离线兜底）

背景
----
`study_area_drive.graphml` 只有机动车道，`travelMode=WALK` 等于"沿车行道步行"。
线上补充步行网（`07_fetch_walk_graph.py`）依赖 Overpass，遇到限流/封 UA 时抓不下来。
本脚本用**已在库的 ROAD 图层**（`data/road/road_clean.gpkg`，含 270 条步行道）构造
一份可用的步行图 `data/road/study_area_walk.graphml`：

- 端点按 1e-6 度（约 0.1 m）量化成节点，OSM 同一路口端点坐标一致，能正确接上；
- 步行不受单行限制，全部边建为双向；
- 边属性写 `length`（米）与 `geometry`（WKT LINESTRING），后端 `RoadGraph` 直接可用；
- 节点 id 用整数序号（后端按 `Long.parseLong` 解析）。

注意：这是**兜底版**，只补进了 ROAD 图层里的步行道，不含 OSM 的 footway/steps/天桥
等细分人行设施。Overpass 恢复后重跑 `07_fetch_walk_graph.py` 覆盖同名文件即可升级。

用法
----
    ./.venv/Scripts/python.exe scripts/08_build_walk_graph_from_road.py
"""

from __future__ import annotations

import sys
from collections import Counter
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)

import geopandas as gpd  # noqa: E402
import networkx as nx  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "data" / "road" / "road_clean.gpkg"
OUT = ROOT / "data" / "road" / "study_area_walk.graphml"

#: 端点量化精度：1e-6 度 ≈ 0.11 m
GRID = 6


def main() -> int:
    if not SRC.is_file():
        print(f"缺少源数据：{SRC}")
        return 1
    gdf = gpd.read_file(SRC)
    print(f"读入 {len(gdf)} 条道路（{SRC.name}）")

    node_id: dict[tuple[float, float], int] = {}
    node_xy: list[tuple[float, float]] = []
    edges: list[tuple[int, int, float, str, str]] = []
    skipped = Counter()

    def node_of(pt) -> int:
        key = (round(float(pt[0]), GRID), round(float(pt[1]), GRID))
        idx = node_id.get(key)
        if idx is None:
            idx = len(node_xy)
            node_id[key] = idx
            node_xy.append(key)
        return idx

    for _, row in gdf.iterrows():
        geom = row.geometry
        if geom is None or geom.is_empty or geom.geom_type != "LineString":
            skipped[geom.geom_type if geom is not None else "None"] += 1
            continue
        coords = list(geom.coords)
        if len(coords) < 2:
            skipped["short"] += 1
            continue
        u = node_of(coords[0])
        v = node_of(coords[-1])
        if u == v:
            skipped["self-loop"] += 1
            continue
        length = float(row.get("LENGTH_M") or 0)
        if length <= 0:
            # 缺长度时用几何长度兜底（度 → 米，纬向 1° ≈ 111 km 粗略换算）
            length = max(1.0, geom.length * 100000)
        cls = str(row.get("ROAD_CLASS") or "")
        wkt = geom.wkt
        edges.append((u, v, length, wkt, cls))

    graph = nx.MultiDiGraph()
    for idx, (x, y) in enumerate(node_xy):
        graph.add_node(idx, x=x, y=y)
    for u, v, length, wkt, cls in edges:
        # 步行不认单行：正反各一条，保证路网连通
        graph.add_edge(u, v, length=length, geometry=wkt, highway=cls, oneway=0)
        graph.add_edge(v, u, length=length, geometry=wkt, highway=cls, oneway=0)

    cls_count = Counter(e[4] for e in edges)
    total_km = sum(e[2] for e in edges) / 1000
    print(f"图：节点 {graph.number_of_nodes()} / 有向边 {graph.number_of_edges()} / 总长 {total_km:.1f} km")
    for name, n in cls_count.most_common():
        print(f"  {name or '(空)':8s}{n}")
    if skipped:
        print(f"跳过：{dict(skipped)}")

    OUT.parent.mkdir(parents=True, exist_ok=True)
    nx.write_graphml(graph, OUT, encoding="utf-8")
    print(f"已写出 {OUT}（{OUT.stat().st_size / 1024 / 1024:.1f} MB）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
