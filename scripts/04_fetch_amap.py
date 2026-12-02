#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""高德 POI 采集 · 命令行入口（复用 GaoDe-poi-crawler 的四叉树模块）

为什么要这个脚本
----------------
那个工具的 GUI 只能用鼠标点，批量或定时跑不方便；但它的 `api.py` /
`quadtree.py` 是纯 Python 模块，可以直接 import。本脚本就是它的无界面外壳，
采集逻辑（四叉树阈值、8 页探测、限频）完全一致，不另造一套。

坐标处理
--------
高德 API 的 polygon 参数要 **GCJ-02**，所以搜索框用高德的行政区边界（GCJ-02）。
返回的 `location` 也是 GCJ-02，落盘前统一反算成 WGS84，再用本项目的
**WGS84 区界**做面裁剪 —— 这样跨区溢出的点（比如江夏区、青山区的幼儿园）
会被剔除，且坐标与路网、其他数据保持同一基准。

用法
----
    python scripts/04_fetch_amap.py --adcode 420111 --types 141204
    python scripts/04_fetch_amap.py --adcode 420111 --types 141204 --keyword 幼儿园
    python scripts/04_fetch_amap.py --adcode 420106 --types 090100 090300

产出
----
    data/raw/amap_<typecode>_<date>.csv
    列名与 GaoDe-poi-crawler 导出完全一致，可直接喂给 03_import_amap.py
"""

from __future__ import annotations

import argparse
import csv
import json
import sys
from datetime import date
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace",
                           line_buffering=True)

ROOT = Path(__file__).resolve().parents[1]
TOOL = ROOT / "tools" / "GaoDe-poi-crawler"
sys.path.insert(0, str(TOOL))

import osm_common as oc  # noqa: E402

from shapely.geometry import Point  # noqa: E402

FIELDS = ["id", "name", "type", "typecode", "address",
          "location_gcj02", "lng_gcj02", "lat_gcj02",
          "lng_wgs84", "lat_wgs84",
          "pname", "cityname", "adname", "adcode", "tel"]


def load_settings() -> tuple[list[str], float, int]:
    """从工具的 config.json 取 Key 与限频参数（不打印 Key）。"""
    cfg = json.loads((TOOL / "config.json").read_text(encoding="utf-8"))
    keys = [k for k in cfg.get("api_keys", []) if k]
    if not keys:
        raise SystemExit("config.json 里没有 api_keys，先填高德 Web服务 Key")
    print(f"[配置] Key {len(keys)} 个，间隔 {cfg.get('request_interval', 0.35)}s，"
          f"阈值 {cfg.get('poi_threshold', 180)}")
    return keys, float(cfg.get("request_interval", 0.35)), int(
        cfg.get("poi_threshold", 180))


def main() -> int:
    ap = argparse.ArgumentParser(description="高德 POI 采集（命令行版）")
    ap.add_argument("--adcode", default="420111", help="行政区代码，默认洪山区")
    ap.add_argument("--types", nargs="+", default=["141204"],
                    help="typecode，多个用空格分隔；如 141204")
    ap.add_argument("--keyword", default="", help="关键词检索（养老院等缺类目时用）")
    ap.add_argument("--date", default=date.today().isoformat())
    ap.add_argument("--no-clip", action="store_true",
                    help="不按区界裁剪（默认裁剪，剔除跨区溢出点）")
    args = ap.parse_args()

    if not TOOL.exists():
        raise SystemExit(f"找不到工具目录：{TOOL}")

    from api import AmapAPI
    from quadtree import QuadTreeSplitter, bbox_from_adcode

    keys, interval, threshold = load_settings()
    api = AmapAPI(keys, request_interval=interval)

    ok, msg = api.test_api_key(keys[0])
    print(f"[Key] 可用性：{msg}")
    if not ok:
        return 2

    bbox = bbox_from_adcode(api, args.adcode)
    if bbox is None:
        raise SystemExit("高德未返回该区边界，检查 adcode")
    print(f"[范围] bbox GCJ-02: [{bbox.min_lng:.4f},{bbox.min_lat:.4f}] - "
          f"[{bbox.max_lng:.4f},{bbox.max_lat:.4f}]")

    splitter = QuadTreeSplitter(api, poi_threshold=threshold, max_workers=1)
    types = "|".join(args.types)
    print(f"[采集] typecode={types} keyword={args.keyword or '（无）'}")
    pois = splitter.quadtree_split(bounds=bbox, keywords=args.keyword,
                                   types=types, on_log=print)
    print(f"[返回] 合计 {len(pois)} 条")

    # ---- 坐标反算 + 区界裁剪
    geom = oc.fetch_district_geometry(args.adcode)
    rows, outside, bad = [], 0, 0
    seen: set[tuple[str, int, int]] = set()
    for p in pois:
        loc = (p.get("location") or "").strip()
        if "," not in loc:
            bad += 1
            continue
        try:
            glon, glat = (float(v) for v in loc.split(",")[:2])
        except ValueError:
            bad += 1
            continue
        lon, lat = oc.gcj02_to_wgs84(glon, glat)
        if not args.no_clip and not geom.covers(Point(lon, lat)):
            outside += 1
            continue
        key = (p.get("name", ""), int(round(lon * 2e4)), int(round(lat * 2e4)))
        if key in seen:
            continue
        seen.add(key)
        rows.append({
            "id": p.get("id", ""),
            "name": p.get("name", ""),
            "type": p.get("type", ""),
            "typecode": p.get("typecode", ""),
            "address": p.get("address", ""),
            "location_gcj02": loc,
            "lng_gcj02": round(glon, 6),
            "lat_gcj02": round(glat, 6),
            "lng_wgs84": round(lon, 6),
            "lat_wgs84": round(lat, 6),
            "pname": p.get("pname", ""),
            "cityname": p.get("cityname", ""),
            "adname": p.get("adname", ""),
            "adcode": p.get("adcode", ""),
            "tel": p.get("tel", ""),
        })

    tag = args.types[0] if len(args.types) == 1 else "multi"
    out = oc.DATA_RAW / f"amap_{tag}_{args.date}.csv"
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS, extrasaction="ignore")
        w.writeheader()
        w.writerows(rows)

    print(f"\n[结果] 入库 {len(rows)} 条（剔除区外 {outside}，无坐标 {bad}）")
    print(f"       {out.relative_to(ROOT)}")
    if rows:
        names = [r["name"] for r in rows[:5]]
        print(f"       样例：{'、'.join(names)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
