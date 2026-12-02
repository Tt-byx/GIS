#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用车道网补步行图的缺口区域（当前用于青山区）

背景
----
`07_fetch_walk_graph.py` 用 Overpass 抓步行网。2026-12-02 夜间 Overpass 主站 403、
镜像 504/502 反复失败，武昌、汉阳抓到了，青山反复拿不到；而青山有 984 个设施，
缺了它步行服务区对青山等于没有。

兜底做法：把车行图（`study_area_drive.graphml`）里落在缺口范围内的边，按步行规则
（双向、保留 length/geometry）并入步行图。精度不如真步行网（缺人行道、天桥、楼梯），
但设施能吸附、服务区能算；Overpass 恢复后重跑 07 覆盖同名文件即可升级。

用法
----
    ./.venv/Scripts/python.exe scripts/09_patch_walk_graph_qingshan.py
    ./.venv/Scripts/python.exe scripts/09_patch_walk_graph_qingshan.py --bbox 114.33 30.55 114.47 30.67
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)

import networkx as nx  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
WALK = ROOT / "data" / "road" / "study_area_walk.graphml"
DRIVE = ROOT / "data" / "road" / "study_area_drive.graphml"

#: 青山区大致外包框（lon_min, lat_min, lon_max, lat_max）
DEFAULT_BBOX = (114.33, 30.55, 114.47, 30.67)
GRID = 6


def main() -> int:
    ap = argparse.ArgumentParser(description="用车行网补步行图缺口")
    ap.add_argument("--bbox", nargs=4, type=float, default=DEFAULT_BBOX,
                    metavar=("LON_MIN", "LAT_MIN", "LON_MAX", "LAT_MAX"))
    args = ap.parse_args()
    lon_min, lat_min, lon_max, lat_max = args.bbox

    if not WALK.is_file() or not DRIVE.is_file():
        print("缺少步行图或车行图")
        return 1

    walk = ox_load = nx.read_graphml(WALK)
    drive = nx.read_graphml(DRIVE)
    print(f"现有步行图：节点 {walk.number_of_nodes()} / 边 {walk.number_of_edges()}")

    def inside(x: float, y: float) -> bool:
        return lon_min <= x <= lon_max and lat_min <= y <= lat_max

    # 复用步行图里已有的节点坐标，端点重合时直接接上（不另建重复节点）
    existing: dict[tuple[float, float], object] = {}
    for nid, d in walk.nodes(data=True):
        existing[(round(float(d["x"]), GRID), round(float(d["y"]), GRID))] = nid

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
        length = float(d.get("length") or 0)
        if length <= 0:
            continue
        geometry = d.get("geometry") or ""
        a = node_of(ux, uy)
        b = node_of(vx, vy)
        if a == b or walk.has_edge(a, b):
            continue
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
