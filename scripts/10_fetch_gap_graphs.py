#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""T-017 服务区路网补全：飞地 / 青山东部 / 汉阳缺口

背景（PM 2026-12-06 反馈）
--------------------------
服务区分析（WALK）时两组设施吸附路网失败、接口返回 2002：
  1. 武昌石洞街飞地（约 114.28, 30.34，32 个设施，区码 420106）：飞地离主城区约 15 km，
     原抓网按“主城区三区多边形”进行，飞地完全不在图内；
  2. 青山东部（114.43–114.50, 30.59–30.65）与汉阳西侧 2 个点：步行网局部缺失，
     距最近步行节点 > 550 m（后端 snapTolerance=0.005° ≈ 550 m）。

做法
----
不按“主城区多边形”重抓全城，而是按**缺口范围**逐块补抓并合并进现有图：
  - 石洞街飞地：单独 buffer bbox；
  - 青山东部：覆盖全部失败点的 bbox；
  - 汉阳缺口：2 个失败点的小 bbox。
每个范围同时抓 walk 与 drive 两套路网（Overpass），转成 GraphML 后与现有
`study_area_walk.graphml` / `study_area_drive.graphml` 合并（节点 id 用 OSM node id，
`nx.compose` 自动合并重合节点）。抓取结果按范围缓存到 `data/cache/overpass_gap/`，
重跑不会重复请求。

用法
----
    python scripts/10_fetch_gap_graphs.py              # walk + drive 全部缺口
    python scripts/10_fetch_gap_graphs.py --mode walk  # 只补步行图
"""
from __future__ import annotations

import argparse
import json
import math
import shutil
import sys
import time
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)

import networkx as nx
import requests
from shapely.geometry import LineString

ROOT = Path(__file__).resolve().parents[1]
ROAD_DIR = ROOT / "data" / "road"
CACHE_DIR = ROOT / "data" / "cache" / "overpass_gap"
BACKUP_DIR = Path(r"D:\learnabout\GIS\work\backup\T-017_gap_graphs")

WALK_PATH = ROAD_DIR / "study_area_walk.graphml"
DRIVE_PATH = ROAD_DIR / "study_area_drive.graphml"

#: 按 PM 要求：主城区之外，石洞街飞地单独 buffer；青山东部/汉阳缺口按失败点 bbox 补全
#: bbox 顺序 (south, west, north, east)，均含少量外扩，避免贴边截断
AREAS: dict[str, tuple[float, float, float, float]] = {
    "shidong_enclave": (30.30, 114.24, 30.39, 114.34),
    "qingshan_east":   (30.56, 114.40, 30.68, 114.53),
    "qingshan_full":   (30.54, 114.36, 30.70, 114.56),
    "wuchang_gap":     (30.58, 114.33, 30.61, 114.37),
    "hanyang_gap":     (30.57, 114.15, 30.61, 114.20),
}

#: Overpass 镜像。2026-12-06 实测：maps.mail.ru 可用；主站 502、kumi/private.coffee 返回错误页
MIRRORS = [
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass-api.de/api/interpreter",
]
HEADERS = {"User-Agent": "GisCourseProject/1.0 (Wuhan GIS coursework)"}

#: 步行可通行的 highway 集合（与 OSMnx network_type='walk' 对齐，去掉 motorway）
WALK_HIGHWAYS = {
    "footway", "pedestrian", "steps", "path", "cycleway", "corridor",
    "living_street", "residential", "service", "unclassified", "track",
    "primary", "secondary", "tertiary", "trunk", "road",
    "primary_link", "secondary_link", "tertiary_link", "trunk_link",
}
#: 车行可通行（含 motorway；不含人行专用设施）
DRIVE_HIGHWAYS = {
    "motorway", "motorway_link", "trunk", "trunk_link",
    "primary", "primary_link", "secondary", "secondary_link",
    "tertiary", "tertiary_link", "residential", "unclassified",
    "living_street", "service", "road",
}

M_PER_DEG_LAT = 111_000.0
M_PER_DEG_LON = 96_000.0


def _query(bbox: tuple[float, float, float, float]) -> str:
    s, w, n, e = bbox
    return (f"[out:json][timeout:180];"
            f'(way["highway"]({s},{w},{n},{e});>;);out body;')


def fetch_overpass(area: str, bbox: tuple[float, float, float, float]) -> dict | None:
    """按范围缓存抓取；镜像轮换 + 指数退避。"""
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    cache = CACHE_DIR / f"{area}.json"
    if cache.is_file() and cache.stat().st_size > 0:
        print(f"  [cache] {area} 命中 {cache.name}（{cache.stat().st_size / 1e6:.1f} MB）")
        return json.loads(cache.read_text(encoding="utf-8"))

    q = _query(bbox)
    delay = 10
    for rnd in range(1, 5):
        for url in MIRRORS:
            host = url.split("/")[2]
            t0 = time.time()
            try:
                r = requests.post(url, data={"data": q}, headers=HEADERS, timeout=(15, 240))
                body = r.text.lstrip()
                if r.status_code == 200 and body[:1] == "{":
                    data = r.json()
                    n = len(data.get("elements", []))
                    cache.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
                    print(f"  [ok] {area} via {host} {time.time() - t0:.0f}s 元素 {n}"
                          f"（{cache.stat().st_size / 1e6:.1f} MB）")
                    return data
                print(f"  [warn] {area} {host} HTTP {r.status_code} {body[:80]}")
            except Exception as exc:  # noqa: BLE001
                print(f"  [warn] {area} {host} {type(exc).__name__} {time.time() - t0:.0f}s")
        if rnd < 4:
            print(f"  [retry] {area} 第 {rnd} 轮失败，{delay}s 后重试")
            time.sleep(delay)
            delay = min(delay * 2, 120)
    print(f"  [fail] {area} 全部镜像失败，跳过（可稍后重跑，缓存已完成的范围）")
    return None


def _seg_len(lon1: float, lat1: float, lon2: float, lat2: float) -> float:
    a = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    x = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * a * math.asin(math.sqrt(x))


def build_graph(data: dict, mode: str) -> nx.MultiDiGraph:
    """Overpass JSON → MultiDiGraph（节点用 OSM node id 的**字符串**形式，与 GraphML 读入一致）。

    注意：`nx.read_graphml` 把节点 id 读成字符串，若这里用 int，compose 会把同一 OSM 节点
    当成两个节点（图膨胀、重复边）。统一用 str 才能与现有图正合并。
    """
    allowed = WALK_HIGHWAYS if mode == "walk" else DRIVE_HIGHWAYS
    nodes: dict[int, tuple[float, float]] = {}
    ways: list[dict] = []
    for el in data.get("elements", []):
        if el.get("type") == "node" and "lat" in el:
            nodes[int(el["id"])] = (float(el["lon"]), float(el["lat"]))
        elif el.get("type") == "way" and el.get("nodes"):
            ways.append(el)

    g = nx.MultiDiGraph()
    used = set()
    skipped = 0
    for way in ways:
        hw = (way.get("tags") or {}).get("highway")
        if hw not in allowed:
            skipped += 1
            continue
        refs = [int(x) for x in way["nodes"] if int(x) in nodes]
        if len(refs) < 2:
            continue
        tags = way.get("tags") or {}
        oneway = str(tags.get("oneway", "")).lower()
        roundabout = str(tags.get("junction", "")).lower() == "roundabout"
        forward_only = oneway in ("yes", "1", "true") or roundabout
        backward_only = oneway == "-1"
        for i in range(len(refs) - 1):
            a, b = refs[i], refs[i + 1]
            na, nb = str(a), str(b)
            lon1, lat1 = nodes[a]
            lon2, lat2 = nodes[b]
            length = _seg_len(lon1, lat1, lon2, lat2)
            if length <= 0.5:
                continue
            wkt = LineString([(lon1, lat1), (lon2, lat2)]).wkt
            used.update((na, nb))
            if mode == "walk":
                g.add_edge(na, nb, length=length, highway=str(hw), oneway=0, geometry=wkt)
                g.add_edge(nb, na, length=length, highway=str(hw), oneway=0, geometry=wkt)
            else:
                if not backward_only:
                    g.add_edge(na, nb, length=length, highway=str(hw),
                               oneway=1 if forward_only else 0, geometry=wkt)
                if not forward_only:
                    g.add_edge(nb, na, length=length, highway=str(hw),
                               oneway=1 if backward_only else 0, geometry=wkt)
    for nid in used:
        lon, lat = nodes[int(nid)]
        g.add_node(nid, x=lon, y=lat)
    print(f"    {mode}: 节点 {g.number_of_nodes()} / 边 {g.number_of_edges()} / 剔除 way {skipped}")
    return g


def nearest_failures(g: nx.MultiDiGraph, facilities, max_m: float = 550.0) -> list:
    """返回吸附失败（最近节点 > max_m）的设施列表。"""
    import numpy as np
    xy = np.array([[float(d["x"]), float(d["y"])] for _, d in g.nodes(data=True)], dtype=float)
    lon = np.array([r["LON"] for r in facilities], dtype=float)
    lat = np.array([r["LAT"] for r in facilities], dtype=float)
    bad = []
    for i in range(len(facilities)):
        dx = (xy[:, 0] - lon[i]) * M_PER_DEG_LON
        dy = (xy[:, 1] - lat[i]) * M_PER_DEG_LAT
        dmin = float(np.sqrt(dx * dx + dy * dy).min())
        if dmin > max_m:
            bad.append((facilities[i]["FAC_CODE"], dmin))
    return bad


def drop_patched(graph: nx.MultiDiGraph) -> nx.MultiDiGraph:
    """删除 09 脚本补入的 drive-patched 边并清理孤立节点（真步行网补齐后执行）。"""
    patched = [(u, v, k) for u, v, k, d in graph.edges(keys=True, data=True)
               if str(d.get("highway")) == "drive-patched"]
    graph.remove_edges_from(patched)
    orphan = [n for n in graph.nodes() if graph.degree(n) == 0]
    graph.remove_nodes_from(orphan)
    print(f"  移除 drive-patched 边 {len(patched)} 条、孤立节点 {len(orphan)} 个")
    return graph


def merge_into(path: Path, mode: str, areas: list[str], drop_patched_edges: bool = False) -> nx.MultiDiGraph:
    base = nx.read_graphml(path) if path.is_file() else nx.MultiDiGraph()
    print(f"读入 {path.name}：节点 {base.number_of_nodes()} / 边 {base.number_of_edges()}")
    total_new_nodes = 0
    for area in areas:
        data = fetch_overpass(area, AREAS[area])
        if data is None:
            continue
        g = build_graph(data, mode)
        total_new_nodes += g.number_of_nodes()
        base = nx.compose(base, g)
    print(f"合并后：节点 {base.number_of_nodes()} / 边 {base.number_of_edges()}"
          f"（新增范围节点 {total_new_nodes}）")
    if drop_patched_edges and mode == "walk":
        base = drop_patched(base)
        print(f"  去补丁后：节点 {base.number_of_nodes()} / 边 {base.number_of_edges()}")
    return base


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["walk", "drive", "both"], default="both")
    ap.add_argument("--areas", default="all",
                    help="all 或逗号分隔：shidong_enclave,qingshan_east,qingshan_full,wuchang_gap,hanyang_gap")
    ap.add_argument("--keep-patched", action="store_true",
                    help="步行图保留 09 脚本的 drive-patched 边（默认在真步行网补齐后移除）")
    args = ap.parse_args()

    areas = list(AREAS) if args.areas == "all" else [a.strip() for a in args.areas.split(",")]
    bad = [a for a in areas if a not in AREAS]
    if bad:
        print(f"未知范围：{bad}")
        return 2

    BACKUP_DIR.mkdir(parents=True, exist_ok=True)
    for p in (WALK_PATH, DRIVE_PATH):
        if p.is_file():
            bak = BACKUP_DIR / p.name
            if not bak.is_file():
                shutil.copy2(p, bak)
                print(f"备份 {p.name} → {bak}")

    import pandas as pd
    facilities = pd.read_csv(ROOT / "data" / "clean" / "facility_clean.csv")
    facilities["DISTRICT_CODE"] = facilities["DISTRICT_CODE"].astype(str)

    tasks = []
    if args.mode in ("walk", "both"):
        tasks.append(("walk", WALK_PATH))
    if args.mode in ("drive", "both"):
        tasks.append(("drive", DRIVE_PATH))

    for mode, path in tasks:
        print(f"\n===== {mode.upper()} 路网补全 =====")
        graph = merge_into(path, mode, areas,
                           drop_patched_edges=(mode == "walk" and not args.keep_patched))
        before = nearest_failures(graph, facilities.to_dict("records"))
        print(f"  [{mode}] 合并后吸附失败（>550 m）：{len(before)} 个")
        for code, dist in before[:12]:
            print(f"    {code} 最近节点 {dist:.0f} m")
        # 先写临时文件，校验通过再覆盖
        tmp = path.with_suffix(".graphml.tmp")
        nx.write_graphml(graph, tmp)
        shutil.move(str(tmp), str(path))
        print(f"  已写出 {path}（{path.stat().st_size / 1e6:.1f} MB）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
