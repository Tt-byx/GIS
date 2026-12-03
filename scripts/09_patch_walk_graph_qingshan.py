#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用车道网补步行图的覆盖缺口

背景
----
`07_fetch_walk_graph.py` 抓 OSM 步行网。2026-12-02 夜间 Overpass 主站 403、镜像 504/502，
青山东部、洪山东部反复拿不到，这些地方的设施吸附不到步行节点，服务区接口直接返回 2002。

做法
----
遍历车行图（`study_area_drive.graphml`），把**落在步行图覆盖缺口**（两端附近 500 m 内
没有任何步行节点）的边补进步行图，边属性标 `highway=drive-patched` 便于日后甄别。
这样既保住已有真步行网的精度，又让缺口区域至少能跑出基于车道的等时圈。

用法
----
    ./.venv/Scripts/python.exe scripts/09_patch_walk_graph_qingshan.py
    ./.venv/Scripts/python.exe scripts/09_patch_walk_graph_qingshan.py --bbox 114.33 30.55 114.47 30.67
"""

from __future__ import annotations

import argparse
import math
import sys
from collections import defaultdict
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)

import networkx as nx  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
WALK = ROOT / "data" / "road" / "study_area_walk.graphml"
DRIVE = ROOT / "data" / "road" / "study_area_drive.graphml"

GRID = 6
#: 端点周围多远没有步行节点就算"缺口"（米）
GAP_METERS = 500.0
#: 粗略米/度，用于快速距离判断
M_PER_LON = 96000.0
M_PER_LAT = 111000.0


def main() -> int:
    ap = argparse.ArgumentParser(description="用车行网补步行图覆盖缺口")
    ap.add_argument("--bbox", nargs=4, type=float, default=None,
                    metavar=("LON_MIN", "LAT_MIN", "LON_MAX", "LAT_MAX"),
                    help="可选：只在指定范围内补（默认补全部缺口）")
    args = ap.parse_args()

    if not WALK.is_file() or not DRIVE.is_file():
        print("缺少步行图或车行图")
        return 1

    walk = nx.read_graphml(WALK)
    drive = nx.read_graphml(DRIVE)
    print(f"现有步行图：节点 {walk.number_of_nodes()} / 边 {walk.number_of_edges()}")

    # 步行节点空间索引（0.01° 一格 ≈ 1 km），判断"附近有没有步行网"
    cells: dict[tuple[int, int], list[tuple[float, float]]] = defaultdict(list)
    existing: dict[tuple[float, float], object] = {}
    for nid, d in walk.nodes(data=True):
        x, y = float(d["x"]), float(d["y"])
        cells[(int(x * 100), int(y * 100))].append((x, y))
        existing[(round(x, GRID), round(y, GRID))] = nid

    def near_walk(x: float, y: float) -> bool:
        gx, gy = int(x * 100), int(y * 100)
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for px, py in cells.get((gx + dx, gy + dy), ()):
                    if math.hypot((x - px) * M_PER_LON, (y - py) * M_PER_LAT) <= GAP_METERS:
                        return True
        return False

    bbox = args.bbox

    def inside(x: float, y: float) -> bool:
        if bbox is None:
            return True
        return bbox[0] <= x <= bbox[2] and bbox[1] <= y <= bbox[3]

    next_id = -1
    added_nodes = 0
    added_edges = 0

    def node_of(x: float, y: float):
        nonlocal next_id, added_nodes
        key = (round(x, GRID), round(y, GRID))
        nid = existing.get(key)
        if nid is None:
            nid = next_id
            next_id -= 1
            walk.add_node(nid, x=x, y=y)
            existing[key] = nid
            added_nodes += 1
        return nid

    for u, v, d in drive.edges(data=True):
        ux, uy = float(drive.nodes[u]["x"]), float(drive.nodes[u]["y"])
        vx, vy = float(drive.nodes[v]["x"]), float(drive.nodes[v]["y"])
        if not (inside(ux, uy) and inside(vx, vy)):
            continue
        # 两端只要有一端已覆盖，就不补（避免把车道塞进已精细的步行区）
        if near_walk(ux, uy) or near_walk(vx, vy):
            continue
        length = float(d.get("length") or 0)
        if length <= 0:
            continue
        # 车行图里有少量边的权值与端点几何严重不符（简化边/跨区边），
        # 直接补进来会造出"走 12 m 到 12 km 外"的捷径，服务区会一下铺满全城，因此跳过
        straight = math.hypot((vx - ux) * M_PER_LON, (vy - uy) * M_PER_LAT)
        if straight > length * 1.5 + 100:
            continue
        a = node_of(ux, uy)
        b = node_of(vx, vy)
        if a == b or walk.has_edge(a, b):
            continue
        geometry = d.get("geometry") or ""
        walk.add_edge(a, b, length=length, geometry=geometry, highway="drive-patched", oneway=0)
        walk.add_edge(b, a, length=length, geometry=geometry, highway="drive-patched", oneway=0)
        added_edges += 2

    print(f"补入节点 {added_nodes} / 有向边 {added_edges}")
    print(f"合并后：节点 {walk.number_of_nodes()} / 边 {walk.number_of_edges()}")

    nx.write_graphml(walk, WALK, encoding="utf-8")
    print(f"已写出 {WALK}（{WALK.stat().st_size / 1024 / 1024:.1f} MB）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
