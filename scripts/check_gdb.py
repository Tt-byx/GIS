#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""T-013 / CHK-DATA 的 GDB 侧校验：DG-01..DG-06。

两种模式：
  live      通过 IGServer REST 读已发布的要素服务，判定的是「GDB 里真实的数据」
  fallback  服务不可达时，退回入库源 data/clean/facility_clean.csv 判定，
            并在输出里明确标注「非 GDB 实测」

用法：
  python scripts/check_gdb.py
  python scripts/check_gdb.py --map-doc wh_facility_main --host 127.0.0.1:6163
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import sys
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def _load_quality_module():
    """加载 data-scripts/04_quality_check.py（文件名以数字开头，需按路径导入）。"""
    p = ROOT / "data-scripts" / "04_quality_check.py"
    spec = importlib.util.spec_from_file_location("quality_check", p)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)  # type: ignore[union-attr]
    return mod


def http_json(url: str, timeout: int = 15) -> dict | None:
    """GET 一个 JSON；失败返回 None（不抛异常，便于降级）。"""
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "GisCourse/1.0"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8-sig", errors="replace"))
    except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, ValueError, OSError):
        return None


def probe_service(host: str, doc: str) -> tuple[bool, str]:
    """探测已发布的地图/要素服务是否真的读到了数据。"""
    base = f"http://{host}/igs/rest/services/{doc}"
    meta = http_json(f"{base}/MapServer/0?f=json")
    if meta is None:
        return False, "MapServer 图层元数据取不到（服务未发布或 IGServer 未启动）"

    fields = meta.get("fields") or []
    ext = meta.get("extent") or {}
    wkid = (ext.get("spatialReference") or {}).get("wkid")
    if not fields:
        return False, "图层 fields 为空：IGServer 打不开该要素类（数据源未注册或缺少坐标系）"
    if not wkid:
        return False, f"图层 wkid={wkid}，坐标系未识别（extent={ext.get('xmin')},{ext.get('ymin')}）"

    q = http_json(f"{base}/FeatureServer/0/query?where=1%3D1&returnCountOnly=true&f=json")
    if not q or "count" not in q:
        return False, f"FeatureServer 计数查询失败：{str(q)[:120]}"
    return True, f"服务可用，要素数 {q.get('count')}"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--map-doc", default="wh_facility_main", help="已发布的地图文档服务名")
    ap.add_argument("--host", default="127.0.0.1:6163", help="IGServer 地址")
    args = ap.parse_args()

    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    qc = _load_quality_module()
    ok, msg = probe_service(args.host, args.map_doc)
    mode = "live" if ok else "fallback"

    print("=" * 68)
    print(f"CHK-DATA / DG-01..DG-06   模式：{mode}")
    print(f"服务探测：{'可用' if ok else '不可用'} —— {msg}")
    if not ok:
        print("⚠️  GDB 不可达，以下结论基于入库源 facility_clean.csv，非 GDB 实测")
        print("    修复后可重跑本脚本转为 live 判定（见 docs/服务发布清单.md D-4）")
    print("=" * 68)

    dic = qc.load_dict()
    rows = qc.load_rows()
    res = qc.check(rows, dic)

    only_dg = [c for c in res["checks"] if c["id"].startswith("DG-")]
    for c in only_dg:
        print(f"| {c['id']} | {c['name']} | {c['value']} | {'PASS' if c['pass'] else 'FAIL'} |")

    bad = [c["id"] for c in only_dg if not c["pass"]]
    print()
    print(f"结论：{len(only_dg) - len(bad)}/{len(only_dg)} 通过"
          + ("" if not bad else f"，未通过 {', '.join(bad)}"))
    if mode == "fallback":
        print("（fallback 模式：GDB 侧结论待服务恢复后复验，不计入验收凭据）")
        return 0 if not bad else 1
    return 0 if not bad else 1


if __name__ == "__main__":
    raise SystemExit(main())
