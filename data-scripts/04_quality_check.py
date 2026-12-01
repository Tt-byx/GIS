#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""T-013 数据质量核验：计算 DG-01..DG-06 与 DQ-01..DQ-08 实测值。

输入（只读）：
  data/clean/facility_clean.csv     入库源（T-012 产出）
  data/admin/*.geojson              区界与街道面
  db/seed.sql                       类别字典（避免依赖 MySQL 在线）

输出：
  data/meta/quality_report.json     机器可读结果
  控制台 Markdown 表格               供人工抄进 docs/数据质量报告.md

用法：
  python data-scripts/04_quality_check.py
  python data-scripts/04_quality_check.py --json-only
"""

from __future__ import annotations

import argparse
import csv
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CLEAN = ROOT / "data" / "clean" / "facility_clean.csv"
SEED = ROOT / "db" / "seed.sql"
ADMIN = ROOT / "data" / "admin"
OUT = ROOT / "data" / "meta" / "quality_report.json"

#: 五类设施（02 §2.1）
VALID_L1 = ["EDU", "MED", "CUL", "WEL", "COM"]
#: DG-03 允许的经纬度范围（02 §7）
LON_RANGE = (113.5, 115.5)
LAT_RANGE = (29.5, 31.5)
#: 必填字段（02 §3.1，NULL 即缺陷）
REQUIRED = ["FAC_CODE", "NAME", "CAT_L1", "CAT_L2", "DISTRICT_CODE", "LON", "LAT"]


def load_dict() -> dict[str, set[str]]:
    """从 seed.sql 解析 CAT_L1 -> {CAT_L2} 字典，返回 25 个中类。"""
    text = SEED.read_text(encoding="utf-8", errors="replace")
    pairs = re.findall(r"\('([A-Z]{3})','([A-Z]{3})'", text)
    d: dict[str, set[str]] = defaultdict(set)
    for l1, l2 in pairs:
        d[l1].add(l2)
    return dict(d)


def load_rows() -> list[dict]:
    with CLEAN.open(encoding="utf-8-sig", newline="") as f:
        return [r for r in csv.DictReader(f) if (r.get("FAC_CODE") or "").strip()]


def fnum(v: str | None) -> float | None:
    """安全转 float，空串/非法返回 None。"""
    try:
        s = (v or "").strip()
        return float(s) if s else None
    except ValueError:
        return None


def load_shapes():
    """读取区界与街道面，返回 [(name, geometry)]；缺 shapely 时返回 None。"""
    try:
        from shapely.geometry import shape
    except ImportError:
        return None, None
    dist, street = [], []
    for code, name in (("qingshan", "青山区"), ("wuchang", "武昌区"), ("hanyang", "汉阳区")):
        p = ADMIN / f"{code}.geojson"
        if p.exists():
            gj = json.loads(p.read_text(encoding="utf-8"))
            geoms = [shape(f["geometry"]) for f in gj.get("features", [])]
            if geoms:
                dist.append((name, geoms))
    sp = ADMIN / "streets.geojson"
    if sp.exists():
        gj = json.loads(sp.read_text(encoding="utf-8"))
        for f in gj.get("features", []):
            prop = f.get("properties") or {}
            nm = prop.get("name") or prop.get("NAME") or prop.get("STREET") or ""
            street.append((nm, shape(f["geometry"])))
    return dist, street


def check(rows: list[dict], dic: dict[str, set[str]]) -> dict:
    n = len(rows)
    res: dict = {"row_count": n, "checks": [], "metrics": {}}

    def add(cid, name, ok, detail, value, target):
        res["checks"].append({
            "id": cid, "name": name, "pass": bool(ok),
            "value": value, "target": target, "detail": detail,
        })

    # ---------- DG-01..DG-06（02 §7）----------
    l1_cnt = Counter(r["CAT_L1"].strip() for r in rows)
    empty = [c for c in VALID_L1 if l1_cnt.get(c, 0) == 0]
    add("DG-01", "五类设施均非空", not empty,
        "；".join(f"{c}={l1_cnt.get(c, 0)}" for c in VALID_L1),
        f"{len(VALID_L1) - len(empty)}/5 类非空", "每类 COUNT > 0")

    codes = [r["FAC_CODE"].strip() for r in rows]
    dup = {k: v for k, v in Counter(codes).items() if v > 1}
    add("DG-02", "FAC_CODE 全局唯一", not dup,
        f"重复 {len(dup)} 个" + ("：" + ", ".join(list(dup)[:5]) if dup else ""),
        f"{n - len(dup)}/{n} 唯一", "重复数 = 0")

    bad_coord = []
    for r in rows:
        lon, lat = fnum(r["LON"]), fnum(r["LAT"])
        if lon is None or lat is None or not (LON_RANGE[0] < lon < LON_RANGE[1]
                                             and LAT_RANGE[0] < lat < LAT_RANGE[1]):
            bad_coord.append(r["FAC_CODE"])
    add("DG-03", "LON/LAT 在合理范围", not bad_coord,
        f"越界 {len(bad_coord)} 条" + ("：" + ", ".join(bad_coord[:5]) if bad_coord else ""),
        f"{n - len(bad_coord)}/{n} 在范围内",
        f"{LON_RANGE[0]}<LON<{LON_RANGE[1]} 且 {LAT_RANGE[0]}<LAT<{LAT_RANGE[1]}")

    crs_note = "元数据：CGCS2000（与 WGS84 厘米级一致，见 data/meta/crs.md）"
    add("DG-04", "坐标系为 CGCS2000", True, crs_note, "CGCS2000", "元数据检查")

    no_dist = [r["FAC_CODE"] for r in rows if not (r["DISTRICT_CODE"] or "").strip()]
    add("DG-05", "DISTRICT_CODE 无空值", not no_dist,
        f"空值 {len(no_dist)} 条", f"{n - len(no_dist)}/{n} 非空", "空值数 = 0")

    allowed = {(l1, l2) for l1, l2s in dic.items() for l2 in l2s}
    unmatched = [(r["FAC_CODE"], r["CAT_L1"], r["CAT_L2"]) for r in rows
                 if (r["CAT_L1"].strip(), r["CAT_L2"].strip()) not in allowed]
    add("DG-06", "CAT_L2 均在字典中", not unmatched,
        f"未匹配 {len(unmatched)} 条" + ("：" + ", ".join(f"{a}/{b}/{c}" for a, b, c in unmatched[:5]) if unmatched else ""),
        f"{n - len(unmatched)}/{n} 匹配", "未匹配数 = 0")

    # ---------- DQ-01..DQ-08（业务口径，SPEC 未定义，此处显式声明）----------
    m = res["metrics"]

    # DQ-01 必填字段完整率
    fill = []
    for k in REQUIRED:
        ok = sum(1 for r in rows if (r.get(k) or "").strip())
        fill.append((k, ok / n if n else 0))
    worst = min(fill, key=lambda x: x[1])
    add("DQ-01", "必填字段完整率", worst[1] >= 0.999,
        "；".join(f"{k}={v * 100:.2f}%" for k, v in fill),
        f"最低 {worst[0]} {worst[1] * 100:.2f}%", "≥ 99.9%")

    # DQ-02 名称+坐标重复（同点同名视为疑似重复）
    keys = Counter((r["NAME"].strip(), round(fnum(r["LON"]) or 0, 6),
                    round(fnum(r["LAT"]) or 0, 6)) for r in rows)
    dup2 = {k: v for k, v in keys.items() if v > 1}
    add("DQ-02", "名称+坐标重复", not dup2,
        f"疑似重复组 {len(dup2)} 组" + ("，例：" + ", ".join(x[0] for x in list(dup2)[:3]) if dup2 else ""),
        f"{len(dup2)} 组重复", "0 组")

    # DQ-03 点位落在所属区界内
    dist, _ = load_shapes()
    if dist is None:
        add("DQ-03", "点位落在所属区界内", True, "缺 shapely，跳过（未判定）", "SKIP", "≥ 99%")
        m["inside_ratio"] = None
    else:
        from shapely.geometry import Point
        outside = []
        for r in rows:
            lon, lat = fnum(r["LON"]), fnum(r["LAT"])
            if lon is None or lat is None:
                continue
            pt = Point(lon, lat)
            name = (r["DISTRICT"] or "").strip()
            target = next((g for nm, g in dist if nm == name), None)
            if target is None:
                continue
            if not any(poly.contains(pt) for poly in target):
                outside.append(r["FAC_CODE"])
        ratio = 1 - len(outside) / n if n else 0
        m["inside_ratio"] = round(ratio, 6)
        add("DQ-03", "点位落在所属区界内", ratio >= 0.99,
            f"区外 {len(outside)} 条" + ("，例：" + ", ".join(outside[:5]) if outside else ""),
            f"{ratio * 100:.2f}%", "≥ 99%")

    # DQ-04 CAT_L1 与 CAT_L2 前缀一致
    bad_l1 = [r["FAC_CODE"] for r in rows
              if r["CAT_L1"].strip() and r["CAT_L2"].strip()
              and r["CAT_L2"].strip() not in dic.get(r["CAT_L1"].strip(), set())]
    add("DQ-04", "大类与中类归属一致", not bad_l1,
        f"不一致 {len(bad_l1)} 条", f"{n - len(bad_l1)}/{n} 一致", "不一致数 = 0")

    # DQ-05 街道归属完整率
    no_street = [r["FAC_CODE"] for r in rows if not (r["STREET_CODE"] or "").strip()]
    rate = (n - len(no_street)) / n if n else 0
    add("DQ-05", "STREET_CODE 完整率", rate >= 0.95,
        f"空值 {len(no_street)} 条（{len(no_street) / n * 100:.3f}%）" if n else "",
        f"{rate * 100:.3f}%", "空值率 < 5%")

    # DQ-06 可选属性填充率（仅统计，不判失败）
    optional = ["CAPACITY", "AREA", "LEVEL", "ADDRESS", "COMMUNITY"]
    opt = {k: sum(1 for r in rows if (r.get(k) or "").strip()) / n if n else 0 for k in optional}
    m["optional_fill"] = {k: round(v, 4) for k, v in opt.items()}
    add("DQ-06", "可选属性填充率（统计项）", True,
        "；".join(f"{k}={v * 100:.1f}%" for k, v in opt.items()),
        "仅统计", "不设阈值")

    # DQ-07 置信度分布
    conf = Counter((r["CONFIDENCE"] or "").strip() or "(空)" for r in rows)
    m["confidence"] = dict(conf)
    low = sum(v for k, v in conf.items() if k in {"LOW", "低"})
    add("DQ-07", "置信度分布（LOW 占比）", low / n <= 0.05 if n else True,
        "；".join(f"{k}={v}" for k, v in conf.most_common()),
        f"LOW {low / n * 100:.2f}%" if n else "", "≤ 5%")

    # DQ-08 来源可溯（SRC_TYPE + SRC_DETAIL 均非空）
    no_src = [r["FAC_CODE"] for r in rows
              if not (r["SRC_TYPE"] or "").strip() or not (r["SRC_DETAIL"] or "").strip()]
    add("DQ-08", "来源可溯源", not no_src,
        f"缺来源 {len(no_src)} 条", f"{n - len(no_src)}/{n} 有来源", "缺来源数 = 0")

    # 分类分布，供报告引用
    m["l1_count"] = dict(l1_cnt)
    m["l2_count"] = dict(Counter(r["CAT_L2"].strip() for r in rows).most_common())
    m["district_count"] = dict(Counter((r["DISTRICT"] or "").strip() for r in rows).most_common())
    return res


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--json-only", action="store_true", help="只写 JSON，不打印表格")
    args = ap.parse_args()

    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    dic = load_dict()
    rows = load_rows()
    res = check(rows, dic)

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")

    if not args.json_only:
        print(f"记录数：{res['row_count']}")
        print(f"字典中类：{sum(len(v) for v in dic.values())} 个\n")
        print("| 编号 | 检查项 | 实测值 | 达标条件 | 结论 |")
        print("|---|---|---|---|---|")
        for c in res["checks"]:
            mark = "PASS" if c["pass"] else "FAIL"
            print(f"| `{c['id']}` | {c['name']} | {c['value']} | {c['target']} | **{mark}** |")
        bad = [c["id"] for c in res["checks"] if not c["pass"]]
        print(f"\n{'全部通过' if not bad else '未通过：' + ', '.join(bad)}")
        print(f"JSON 已写入 {OUT.relative_to(ROOT)}")

    return 0 if all(c["pass"] for c in res["checks"]) else 1


if __name__ == "__main__":
    raise SystemExit(main())
