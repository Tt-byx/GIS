#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""T-027 派生表重算：按最新 facility_clean.csv 重建 STAT_DISTRICT。

口径（与 2026-11-18 批次一致）：
  count     = 单元内该类设施数
  density   = count / 单元面积(km²)         分母为 0/NULL → NULL
  perCapita = count / 常住人口 × 10000      分母为 0/NULL → NULL
  CAT_L1 额外产出 'ALL' 合计行；层级为 district 与 street 各一套。

输入：data/clean/facility_clean.csv
      data/admin/street_reference.csv     （街道人口/面积）
      db/seed.sql                         （区人口/面积）
输出：data/stats/stat_district_import.sql  （DELETE + INSERT，覆盖旧文件）

用法：
  python data-scripts/06_build_stats.py            # 只生成 SQL
  python data-scripts/06_build_stats.py --apply    # 生成并直接导入 MySQL
"""

from __future__ import annotations

import argparse
import csv
import re
import subprocess
import sys
from collections import Counter, defaultdict
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CLEAN = ROOT / "data" / "clean" / "facility_clean.csv"
STREET_REF = ROOT / "data" / "admin" / "street_reference.csv"
SEED = ROOT / "db" / "seed.sql"
OUT_SQL = ROOT / "data" / "stats" / "stat_district_import.sql"

CATS = ["EDU", "MED", "CUL", "WEL", "COM"]
MYSQL = r"C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe"


def load_districts() -> dict[str, dict]:
    """从 seed.sql 解析区级 代码 -> (名称, 面积, 人口)。"""
    text = SEED.read_text(encoding="utf-8", errors="replace")
    out: dict[str, dict] = {}
    for code, name, area, pop in re.findall(
        r"\('(\d{6})','([^']+)',\s*([\d.]+),\s*(\d+)\s*,", text
    ):
        out[code] = {"name": name, "area": float(area), "pop": int(pop)}
    return out


def load_streets() -> dict[str, dict]:
    """从 street_reference.csv 读街道 代码 -> (名称, 面积, 人口, 所属区码)。"""
    out: dict[str, dict] = {}
    with STREET_REF.open(encoding="utf-8-sig", newline="") as f:
        for r in csv.DictReader(f):
            code = (r.get("STREET_CODE") or "").strip()
            if not code:
                continue
            out[code] = {
                "name": (r.get("STREET_NAME") or "").strip(),
                "area": float(r["AREA_KM2"]) if r.get("AREA_KM2") else None,
                "pop": int(r["POP_TOTAL"]) if r.get("POP_TOTAL") else None,
                "dist": (r.get("DIST_CODE") or "").strip(),
            }
    return out


def ratio(num: int, den: float | None, scale: float = 1.0) -> float | None:
    if not den:
        return None
    return round(num / den * scale, 4)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true", help="生成后直接导入 MySQL")
    ap.add_argument("--date", default="2026-12-01", help="DATA_DATE，默认 2026-12-01")
    args = ap.parse_args()

    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    dists = load_districts()
    streets = load_streets()
    rows = [r for r in csv.DictReader(CLEAN.open(encoding="utf-8-sig", newline=""))
            if (r.get("FAC_CODE") or "").strip()]

    # 计数：层级 -> 单元码 -> 类别 -> 数量
    cnt = defaultdict(lambda: defaultdict(Counter))   # cnt[层级][单元码][类别] -> 数量
    for r in rows:
        l1 = (r["CAT_L1"] or "").strip()
        if l1 not in CATS:
            continue
        d = (r["DISTRICT_CODE"] or "").strip()
        s = (r["STREET_CODE"] or "").strip()
        if d:
            cnt["district"][d][l1] += 1
            cnt["district"][d]["ALL"] += 1
        if s:
            cnt["street"][s][l1] += 1
            cnt["street"][s]["ALL"] += 1

    values: list[str] = []
    total_fac = 0

    for code, info in sorted(dists.items()):
        for cat in CATS + ["ALL"]:
            n = cnt["district"].get(code, Counter()).get(cat, 0)
            if cat == "ALL":
                total_fac += n
            for metric, val in (
                ("count", float(n)),
                ("density", ratio(n, info["area"])),
                ("perCapita", ratio(n, info["pop"], 10000)),
            ):
                v = "NULL" if val is None else f"{val:.4f}"
                values.append(
                    f"('district','{code}','{info['name']}','{cat}','{metric}',{v},"
                    f"{info['pop']},'{n}','{args.date}',NOW())"
                )

    for code, info in sorted(streets.items()):
        for cat in CATS + ["ALL"]:
            n = cnt["street"].get(code, Counter()).get(cat, 0)
            for metric, val in (
                ("count", float(n)),
                ("density", ratio(n, info["area"])),
                ("perCapita", ratio(n, info["pop"], 10000)),
            ):
                v = "NULL" if val is None else f"{val:.4f}"
                pop = "NULL" if info["pop"] is None else str(info["pop"])
                values.append(
                    f"('street','{code}','{info['name']}','{cat}','{metric}',{v},"
                    f"{pop},'{n}','{args.date}',NOW())"
                )

    lines = [
        "-- 由 data-scripts/06_build_stats.py 生成，请勿手改",
        f"-- 数据源：data/clean/facility_clean.csv（{len(rows)} 条）",
        f"-- DATA_DATE：{args.date}　生成日期：{date.today()}",
        "USE gis_facility;",
        "DELETE FROM STAT_DISTRICT;",
        "INSERT INTO STAT_DISTRICT",
        "  (LEVEL, UNIT_CODE, UNIT_NAME, CAT_L1, METRIC, METRIC_VALUE, POP_TOTAL, FAC_COUNT, DATA_DATE, CALC_TIME)",
        "VALUES",
    ]
    body = ",\n".join(values)
    lines.append(body + ";")
    OUT_SQL.parent.mkdir(parents=True, exist_ok=True)
    OUT_SQL.write_text("\n".join(lines) + "\n", encoding="utf-8")

    print(f"设施 {len(rows)} 条 → 生成 {len(values)} 行统计")
    print(f"区级 {len(dists)} 个 × 6 类 × 3 指标 = {len(dists) * 18} 行")
    print(f"街道 {len(streets)} 个 × 6 类 × 3 指标 = {len(streets) * 18} 行")
    print(f"全类合计校验：district ALL count 之和 = {total_fac}")
    print(f"已写入 {OUT_SQL.relative_to(ROOT)}")

    if args.apply:
        cmd = [MYSQL, "-uroot", "-p123456", "--default-character-set=utf8mb4",
               "-e", f"source {OUT_SQL.as_posix()}"]
        r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
        err = "\n".join(l for l in (r.stderr or "").splitlines() if "Using a password" not in l)
        if r.returncode != 0:
            print("导入失败：\n" + err)
            return 1
        print("已导入 MySQL")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
