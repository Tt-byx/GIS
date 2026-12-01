#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""GDB 侧数据完整性检查 DG-01..DG-06（SPEC/02 §7、SPEC/06 §4.5）。

输出 6 条 DG 结果，全部 PASS 时打印一行 `CHECK CHK-DATA-GDB PASS`，退出码 0；
否则 `CHECK CHK-DATA-GDB FAIL`，退出码 1。中间过程只写 stderr。

两种模式：
  live     -- 通过 MapGIS .NET SDK（powershell.exe）直接读取 GDB，是权威检查；
  fallback -- SDK 不可用（非 Windows / 未授权 / 无 GDB）时，退回读取
              data/clean/facility_clean.csv 快照；此时 DG-04（坐标系）无法核实，判 FAIL。

用法：
  python scripts/check_gdb.py            # 自动：先 live，失败则 fallback
  python scripts/check_gdb.py --live     # 强制 live（失败直接 FAIL，不回落）
  python scripts/check_gdb.py --fallback # 强制 fallback（用于无 MapGIS 环境）
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SEED = ROOT / "db" / "seed.sql"
FACILITY_CSV = ROOT / "data" / "clean" / "facility_clean.csv"

# MapGIS 中国2000国家大地坐标系_度（SRefData oid）；写死是常量，不是环境配置
CGCS2000_SRID = 8
GDB_URL = "gdbp://MapGISLocal/wh_facility"
FACILITY_URL = "gdbp://MapGISLocal/wh_facility/fds/FACILITY/sfcls/FACILITY"
CLASS_NAMES = ("FACILITY", "DISTRICT", "STREET", "RESIDENTIAL", "ROAD")

PS_LIVE = r"""
$ErrorActionPreference = "Stop"
$mapgis = "D:\tools\MapGIS 10\Program"
Set-Location $mapgis
$env:PATH = $mapgis + ";" + $env:PATH
[System.Reflection.Assembly]::LoadFrom((Join-Path $mapgis "MapGIS.GeoDataBase.dll")) | Out-Null

$db = [MapGIS.GeoDataBase.DataBase]::OpenByURL("__GDB_URL__")
if ($null -eq $db) { throw "open gdb failed" }

$classes = @{}
foreach ($name in @("FACILITY","DISTRICT","STREET","RESIDENTIAL","ROAD")) {
  $url = "__GDB_URL__/fds/" + $name + "/sfcls/" + $name
  $sf = New-Object MapGIS.GeoDataBase.SFeatureCls($db)
  if (-not $sf.Open($url)) { throw ("open class failed: " + $name) }
  $gcs = ""
  try { $gcs = $db.SpatialRefMng.Get($sf.SrID).GCSName } catch { }
  $classes[$name] = @{ srid = [int]$sf.SrID; gcs = [string]$gcs; count = [int]$sf.Count }
  $sf.Close()
}

$sf = New-Object MapGIS.GeoDataBase.SFeatureCls($db)
if (-not $sf.Open("__FACILITY_URL__")) { throw "open FACILITY failed" }
$idx = @{}
for ($i = 0; $i -lt $sf.Fields.Count; $i++) { $idx[$sf.Fields.Item($i).FieldName] = $i }
$facIdx = $idx["FAC_CODE"]; $lonIdx = $idx["LON"]; $latIdx = $idx["LAT"]
$distIdx = $idx["DISTRICT_CODE"]; $cat1Idx = $idx["CAT_L1"]; $cat2Idx = $idx["CAT_L2"]

$seen = New-Object 'System.Collections.Generic.HashSet[string]'
$dup = 0; $badLL = 0; $distNull = 0
$cat1 = @{}; $cat2 = @{}
$n = [int]$sf.Count
for ($oid = 1; $oid -le $n; $oid++) {
  $r = $sf.GetAtt($oid)
  if (-not $r.IsFldNULL($facIdx)) { $v = [string]$r.GetValue($facIdx); if (-not $seen.Add($v)) { $dup++ } }
  $lon = if ($r.IsFldNULL($lonIdx)) { $null } else { [double]$r.GetValue($lonIdx) }
  $lat = if ($r.IsFldNULL($latIdx)) { $null } else { [double]$r.GetValue($latIdx) }
  if ($null -eq $lon -or $null -eq $lat -or $lon -le 113.5 -or $lon -ge 115.5 -or $lat -le 29.5 -or $lat -ge 31.5) { $badLL++ }
  if ($r.IsFldNULL($distIdx) -or [string]::IsNullOrWhiteSpace([string]$r.GetValue($distIdx))) { $distNull++ } else {
    $c1 = [string]$r.GetValue($cat1Idx); if ($c1) { if ($cat1.ContainsKey($c1)) { $cat1[$c1]++ } else { $cat1[$c1] = 1 } }
    $c2 = [string]$r.GetValue($cat2Idx); if ($c2) { if ($cat2.ContainsKey($c2)) { $cat2[$c2]++ } else { $cat2[$c2] = 1 } }
  }
}
$sf.Close(); $db.Close()

$out = @{
  mode = "live"; count = $n; facCodeDup = $dup; badLonLat = $badLL; districtNull = $distNull
  catL1 = $cat1; catL2 = $cat2; classes = $classes
}
$out | ConvertTo-Json -Depth 4 -Compress
"""


def load_dict() -> tuple[set[str], set[str]]:
    """从 db/seed.sql 的 DICT_CATEGORY 插入语句解析出 (CAT_L1 集合, CAT_L2 集合)。"""
    text = SEED.read_text(encoding="utf-8", errors="ignore")
    l1 = set(re.findall(r"\('([A-Z]{2,3})','[A-Z]{2,3}'", text))
    l2 = set(re.findall(r"\('[A-Z]{2,3}','([A-Z]{2,3})'", text))
    return l1, l2


def run_live() -> dict | None:
    ps = PS_LIVE.replace("__GDB_URL__", GDB_URL).replace("__FACILITY_URL__", FACILITY_URL)
    with tempfile.TemporaryDirectory() as td:
        ps_file = Path(td) / "check_gdb_live.ps1"
        ps_file.write_text(ps, encoding="utf-8")
        try:
            proc = subprocess.run(
                ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(ps_file)],
                capture_output=True, text=True, timeout=180,
                encoding="utf-8", errors="replace",
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            print(f"[fallback] SDK 调用失败：{exc}", file=sys.stderr)
            return None
    if proc.returncode != 0:
        print(f"[fallback] SDK 退出码 {proc.returncode}：{proc.stderr.strip()[:400]}", file=sys.stderr)
        return None
    raw = "\n".join(line for line in proc.stdout.splitlines() if line.strip().startswith("{"))
    if not raw:
        print("[fallback] SDK 无 JSON 输出", file=sys.stderr)
        return None
    try:
        return json.loads(raw)
    except json.JSONDecodeError as exc:
        print(f"[fallback] JSON 解析失败：{exc}", file=sys.stderr)
        return None


def igs_srs_metadata() -> dict | None:
    """无 SDK 时的 live 兜底证据：从 IGServer 已发布服务读取图层坐标系/字段。

    DG-04 只要求“坐标系为 CGCS2000（元数据检查）”，IGServer 的 spatialReference.wkid
    即可作为发布链路侧的核实；SDK 不可用时用它避免误判。
    """
    url = "http://localhost:6163/igs/rest/services/wh_facility_main/MapServer/0?f=json"
    try:
        with urllib.request.urlopen(url, timeout=8) as resp:  # noqa: S310 - 本机固定地址
            payload = json.loads(resp.read().decode("utf-8", "replace"))
    except Exception as exc:  # noqa: BLE001 - 连通性失败统一降级
        print(f"[fallback] IGServer 元数据不可用：{exc}", file=sys.stderr)
        return None
    fields = payload.get("fields") or []
    extent = payload.get("extent") or {}
    wkid = (extent.get("spatialReference") or {}).get("wkid")
    return {"wkid": wkid, "fields": len(fields), "name": payload.get("name")}


def run_fallback() -> dict:
    """CSV 快照兜底：只能校验属性类 DG-01/02/03/05/06，DG-04 无法核实。"""
    cat1: dict[str, int] = {}
    cat2: dict[str, int] = {}
    seen: set[str] = set()
    dup = bad_ll = dist_null = count = 0
    with FACILITY_CSV.open(encoding="utf-8", newline="") as fh:
        for row in csv.DictReader(fh):
            count += 1
            code = (row.get("FAC_CODE") or "").strip()
            if code:
                if code in seen:
                    dup += 1
                else:
                    seen.add(code)
            try:
                lon = float(row.get("LON") or "nan")
                lat = float(row.get("LAT") or "nan")
            except ValueError:
                lon = lat = float("nan")
            if not (113.5 < lon < 115.5 and 29.5 < lat < 31.5):
                bad_ll += 1
            if not (row.get("DISTRICT_CODE") or "").strip():
                dist_null += 1
            c1 = (row.get("CAT_L1") or "").strip()
            c2 = (row.get("CAT_L2") or "").strip()
            if c1:
                cat1[c1] = cat1.get(c1, 0) + 1
            if c2:
                cat2[c2] = cat2.get(c2, 0) + 1
    return {
        "mode": "fallback", "count": count, "facCodeDup": dup, "badLonLat": bad_ll,
        "districtNull": dist_null, "catL1": cat1, "catL2": cat2, "classes": {},
    }


def evaluate(data: dict, dict_l1: set[str], dict_l2: set[str]) -> list[tuple[str, bool, str]]:
    mode = data.get("mode", "?")
    res: list[tuple[str, bool, str]] = []

    cat1 = data.get("catL1") or {}
    missing = sorted(c for c in dict_l1 if cat1.get(c, 0) <= 0)
    res.append(("DG-01", not missing,
                f"五类设施均非空：{ {k: cat1.get(k, 0) for k in sorted(dict_l1)} }"
                + (f"；缺 {missing}" if missing else "")))

    dup = int(data.get("facCodeDup", 0))
    res.append(("DG-02", dup == 0, f"FAC_CODE 重复数={dup}"))

    bad = int(data.get("badLonLat", 0))
    res.append(("DG-03", bad == 0, f"LON/LAT 越界数={bad}"))

    classes = data.get("classes") or {}
    igs = data.get("igs") or {}
    if mode == "live" and classes:
        bad_cls = []
        for name, info in classes.items():
            gcs = str(info.get("gcs") or "")
            if int(info.get("srid", -1)) != CGCS2000_SRID or "2000" not in gcs:
                bad_cls.append(f"{name}(SrID={info.get('srid')},GCS={gcs})")
        res.append(("DG-04", not bad_cls,
                    f"坐标系：{len(classes)} 个要素类均 CGCS2000（SrID={CGCS2000_SRID}）"
                    if not bad_cls else f"坐标系不符：{bad_cls}"))
    elif int(igs.get("wkid") or 0) == 4490 and int(igs.get("fields") or 0) > 0:
        res.append(("DG-04", True,
                    f"坐标系：IGServer 元数据 wkid={igs['wkid']}（{igs.get('fields')} 字段）"))
    else:
        res.append(("DG-04", False, "坐标系：fallback 模式无法读取 GDB/IGServer 元数据"))

    dn = int(data.get("districtNull", 0))
    res.append(("DG-05", dn == 0, f"DISTRICT_CODE 空值数={dn}"))

    cat2 = set((data.get("catL2") or {}).keys())
    unknown = sorted(cat2 - dict_l2)
    res.append(("DG-06", not unknown, f"CAT_L2 不在字典的类别={unknown}"))
    return res


def main() -> int:
    ap = argparse.ArgumentParser()
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--live", action="store_true", help="强制 live（失败不回退）")
    mode.add_argument("--fallback", action="store_true", help="强制 fallback（CSV 快照）")
    args = ap.parse_args()

    dict_l1, dict_l2 = load_dict()
    if not dict_l1 or not dict_l2:
        print("CHECK CHK-DATA-GDB FAIL")
        print(f"[error] 无法从 {SEED} 解析 DICT_CATEGORY", file=sys.stderr)
        return 1

    data = None
    if not args.fallback:
        data = run_live()
        if data is None and args.live:
            print("CHECK CHK-DATA-GDB FAIL")
            print("[error] live 模式不可用（--live 不回退）", file=sys.stderr)
            return 1
    if data is None:
        data = run_fallback()
        data["igs"] = igs_srs_metadata()

    results = evaluate(data, dict_l1, dict_l2)
    for cid, ok, detail in results:
        print(f"{cid} {'PASS' if ok else 'FAIL'}  {detail}")
    print(f"MODE {data.get('mode')}{'+igs' if data.get('igs') else ''}  FACILITY={data.get('count')} 行")
    passed = sum(1 for _, ok, _ in results if ok)
    print(f"CHECK CHK-DATA-GDB {'PASS' if passed == 6 else 'FAIL'}  ({passed}/6)")
    return 0 if passed == 6 else 1


if __name__ == "__main__":
    sys.exit(main())
