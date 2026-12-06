#!/usr/bin/env python3
"""CHK-API：8 个业务接口的在线冒烟（SPEC/06-testing §3 CHK-API）。

输出契约与 scripts/check.sh 一致：stdout **只打一行**摘要，详细过程写 scripts/.log/CHK-API.log。
退出码：0=全部 PASS（含 SKIP）；1=至少一项 FAIL；2=环境不可用（服务没起、python 缺依赖）。

用法：
    python scripts/check_api.py                 # 默认 http://127.0.0.1:8080
    API_BASE=http://127.0.0.1:8081 python scripts/check_api.py

只依赖标准库，不引 requests。API-02 依赖 IGServer 已发布要素服务：
服务未发布时接口按契约返回 2002，本脚本记为 SKIP 而不是 FAIL（不是接口 bug，见 docs/接口约定.md §11-6）。

鉴权（2026-12-06）：除登录/注册/健康检查外，`/api/v1/**` 已要求 `Authorization: Bearer <token>`
（T-024 之后的登录注册功能）。脚本启动时自动登录；账号可用环境变量
`API_USER` / `API_PASS` 指定（缺省 check_api / Check@Api123），不存在则先注册再登录。
也可以用 `API_TOKEN` 直接注入现成令牌。
"""
from __future__ import annotations

import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

BASE = os.environ.get("API_BASE", "http://127.0.0.1:8080").rstrip("/")
ROOT = Path(__file__).resolve().parent.parent
LOG = ROOT / "scripts" / ".log" / "CHK-API.log"

FAILS: list[str] = []
SKIPS: list[str] = []
PASSES: list[str] = []
TOKEN: str = ""


def log(line: str = "") -> None:
    LOG.parent.mkdir(parents=True, exist_ok=True)
    with LOG.open("a", encoding="utf-8") as fp:
        fp.write(line + "\n")


def http(method: str, path: str, body: dict | None = None, timeout: int = 60):
    """返回 (status, headers, payload_bytes)。HTTP 4xx/5xx 不抛异常，交给断言判断。"""
    url = BASE + path
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    if TOKEN and not path.startswith("/api/v1/auth/"):
        req.add_header("Authorization", "Bearer " + TOKEN)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, dict(resp.headers), resp.read()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read()


def ensure_login() -> str:
    """登录拿令牌；账号不存在则自动注册。返回空串表示失败。"""
    global TOKEN
    token = os.environ.get("API_TOKEN", "").strip()
    if token:
        TOKEN = token
        log("使用环境变量 API_TOKEN")
        return token
    user = os.environ.get("API_USER", "check_api")
    password = os.environ.get("API_PASS", "Check@Api123")
    # 先尝试登录
    for attempt in ("login", "register+login"):
        _, _, raw = http("POST", "/api/v1/auth/login", {"username": user, "password": password})
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            data = {}
        if data.get("code") == 0:
            TOKEN = data["data"]["token"]
            log(f"登录成功 username={user}（{attempt}）")
            return TOKEN
        if attempt == "login":
            # 账号不存在时注册（已存在会返回 1006，忽略后二次登录即可暴露真实原因）
            http("POST", "/api/v1/auth/register",
                 {"username": user, "password": password, "realName": "接口自检"})
    log(f"[FAIL] 自动登录失败 username={user}（可用 API_TOKEN/API_USER/API_PASS 指定）")
    return ""


def envelope(path: str, method: str = "GET", body: dict | None = None, timeout: int = 60):
    status, _, raw = http(method, path, body, timeout)
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        raise AssertionError(f"{path} 返回非 JSON（HTTP {status}）：{raw[:120]!r}")
    log(f"{method} {path} -> HTTP {status} code={data.get('code')} msg={data.get('msg')}")
    return status, data


def check(name: str, fn) -> None:
    try:
        result = fn()
    except AssertionError as e:
        FAILS.append(f"{name}: {e}")
        log(f"[FAIL] {name}: {e}")
    except Exception as e:  # 网络/解析异常都算失败，但不吞掉类型
        FAILS.append(f"{name}: {type(e).__name__} {e}")
        log(f"[FAIL] {name}: {type(e).__name__} {e}")
    else:
        if result == "SKIP":
            SKIPS.append(name)
            log(f"[SKIP] {name}")
        else:
            PASSES.append(name)
            log(f"[PASS] {name}")


# ------------------------------------------------------------------ 各接口断言

def api01_dict():
    _, data = envelope("/api/v1/meta/dict")
    assert data["code"] == 0, f"code={data['code']}"
    d = data["data"]
    assert len(d["categories"]) == 5, f"大类 {len(d['categories'])} 个"
    l2 = sum(len(c["children"]) for c in d["categories"])
    assert l2 == 25, f"中类合计 {l2}"
    assert len(d["districts"]) == 3, f"区 {len(d['districts'])} 个"
    assert len(d["streets"]) == 36, f"街道 {len(d['streets'])} 个"
    assert isinstance(d["tiandituToken"], str), "tiandituToken 不是字符串"
    assert "__FILL_AT_DEPLOY__" not in d["tiandituToken"], "tiandituToken 泄露占位符原文"
    raw = json.dumps(d, ensure_ascii=False)
    for banned in ("CAT_L1", "L1_NAME", "SORT_NO"):
        assert banned not in raw, f"响应里出现原始列名 {banned}"
    first = d["categories"][0]
    assert {"l1", "l1Name", "color", "children"} <= set(first), "大类字段缺项"


def api02_validation():
    _, bad = envelope("/api/v1/facilities?size=201")
    assert bad["code"] == 1002, f"size=201 应 1002，实际 {bad['code']}"
    _, bad = envelope("/api/v1/facilities?page=0")
    assert bad["code"] == 1001, f"page=0 应 1001，实际 {bad['code']}"
    _, bad = envelope("/api/v1/facilities?categoryL1=XXX")
    assert bad["code"] == 1002, f"categoryL1=XXX 应 1002，实际 {bad['code']}"


def api02_query():
    _, data = envelope("/api/v1/facilities?size=2")
    if data["code"] == 2002:
        return "SKIP"  # IGServer 未发布服务，契约允许「数据未就绪」
    assert data["code"] == 0, f"code={data['code']} msg={data['msg']}"
    d = data["data"]
    assert {"total", "page", "size", "list"} == set(d), f"顶层键 {sorted(d)}"
    assert isinstance(d["list"], list), "list 不是数组"
    raw = json.dumps(d, ensure_ascii=False)
    assert '"FID"' not in raw and '"CAT_L1"' not in raw, "响应泄露 FID/CAT_L1"
    for item in d["list"]:
        assert len(item) == 24, f"元素字段数 {len(item)} != 24"


def api03_suggest():
    kw = urllib.parse.quote("红钢城")
    _, data = envelope(f"/api/v1/facilities/suggest?kw={kw}&city={urllib.parse.quote('武汉')}")
    if data["code"] in (3001, 5000):
        # 未注入 AMAP_KEY（环境变量）时的部署配置缺失：不是接口 bug，
        # 但部署验收 MUST 注入后再跑这一项，否则演示第 6 步名称补全会失败。
        log(f"[SKIP] API-03 高德 Key 未注入或上游不可用：code={data['code']} msg={data['msg']}")
        return "SKIP"
    assert data["code"] == 0, f"code={data['code']} msg={data['msg']}"
    items = data["data"]["list"]
    assert isinstance(items, list), "list 不是数组"
    for item in items:
        assert set(item) == {"name", "district", "lon", "lat"}, f"字段 {sorted(item)}"
        assert "市" not in item["district"], f"district 未截到区级：{item['district']}"
    key = os.environ.get("AMAP_KEY", "")
    if key:
        assert key not in json.dumps(data, ensure_ascii=False), "响应里出现高德 Key"


def api04_stats():
    _, data = envelope("/api/v1/statistics/district?level=district&metric=count&categoryL1=ALL")
    assert data["code"] == 0, f"区级 code={data['code']}"
    d = data["data"]
    assert len(d["list"]) == 3, f"区级 {len(d['list'])} 行"
    assert d["unit"] == "个", f"count 的 unit={d['unit']}"
    _, data = envelope("/api/v1/statistics/district?level=street&metric=density&categoryL1=ALL")
    assert data["code"] == 0, f"街道级 code={data['code']}"
    d = data["data"]
    assert len(d["list"]) == 36, f"街道级 {len(d['list'])} 行"
    assert d["unit"] == "个/km²", f"density 的 unit={d['unit']}"
    for row in d["list"]:
        assert row["value"] is None or isinstance(row["value"], (int, float)), "value 类型异常"


def api06_accessibility():
    body = {"categoryL2": "CHC", "thresholdMinutes": 15, "decay": "GAUSSIAN"}
    _, data = envelope("/api/v1/analysis/accessibility", "POST", body, timeout=90)
    assert data["code"] == 0, f"code={data['code']} msg={data['msg']}"
    d = data["data"]
    breaks = d["breaks"]
    assert len(breaks) == 6, f"breaks 长度 {len(breaks)}"
    assert breaks == sorted(breaks), f"breaks 非递增 {breaks}"
    assert breaks[0] == d["stats"]["min"] and breaks[-1] == d["stats"]["max"], "breaks 首末未对齐 min/max"
    assert len(d["results"]) > 0, "results 为空"
    assert all(1 <= r["level"] <= 5 for r in d["results"]), "level 越界"
    assert "capacityFallback" in d["stats"], "stats 缺 capacityFallback"

    _, second = envelope("/api/v1/analysis/accessibility", "POST", body, timeout=90)
    d2 = second["data"]
    assert d2["taskId"] == d["taskId"], f"幂等失效：{d['taskId']} -> {d2['taskId']}"
    assert d2["elapsedMs"] == 0, f"缓存命中 elapsedMs={d2['elapsedMs']}"
    d.pop("elapsedMs")
    d2.pop("elapsedMs")
    assert d == d2, "同参数两次响应除 elapsedMs 外不一致"


def api07_export_csv():
    status, headers, raw = http("POST", "/api/v1/export/excel",
                                {"type": "STAT_DISTRICT", "format": "csv",
                                 "params": {"level": "street"}, "filename": "分区统计"})
    assert status == 200, f"HTTP {status}"
    assert raw[:3] == b"\xef\xbb\xbf", f"csv 缺 BOM：{raw[:3]!r}"
    rows = int(headers.get("X-Row-Count", -1))
    assert rows == 36, f"X-Row-Count={rows}"
    cd = headers.get("Content-Disposition", "")
    assert "filename*=UTF-8''" in cd, "缺 filename*"
    assert "filename=\"export_" in cd, f"ASCII 回落名丢了时间戳：{cd}"
    log(f"csv {rows} 行, {len(raw)} 字节, {cd}")


def api07_export_xlsx():
    status, headers, raw = http("POST", "/api/v1/export/excel",
                                {"type": "COVERAGE", "format": "xlsx", "params": {}})
    assert status == 200, f"HTTP {status}"
    ctype = headers.get("Content-Type", "")
    assert "spreadsheetml" in ctype, f"Content-Type={ctype}"
    assert raw[:2] == b"PK", "xlsx 不是 zip 容器"
    assert int(headers.get("X-Row-Count", -1)) == 360, f"X-Row-Count={headers.get('X-Row-Count')}"


def api07_export_invalid():
    _, data = envelope("/api/v1/export/excel", "POST", {"type": "PDF", "format": "csv", "params": {}})
    assert data["code"] == 1001, f"非法 type 应 1001，实际 {data['code']}"
    assert data["data"] is None, "错误响应 data 必须为 null"


def api08_health():
    _, data = envelope("/api/v1/health")
    assert data["code"] == 0, f"code={data['code']}"
    comps = data["data"]["components"]
    assert comps["mysql"] == "UP", f"mysql={comps['mysql']}"
    for key in ("igs", "odMatrix"):
        assert key in comps, f"缺组件 {key}"


def main() -> int:
    LOG.parent.mkdir(parents=True, exist_ok=True)
    LOG.write_text("", encoding="utf-8")  # 每次重跑覆盖，避免历史 FAIL 混进来
    log(f"API_BASE={BASE} python={sys.version.split()[0]}")
    if not ensure_login():
        print(f"CHECK CHK-API FAIL 无法登录（{BASE}）：请检查后端/账号配置 | 详见 {LOG}")
        return 2
    started = time.time()

    checks = [
        ("API-01 字典", api01_dict),
        ("API-02 参数校验", api02_validation),
        ("API-02 查询", api02_query),
        ("API-03 名称补全", api03_suggest),
        ("API-04 分区统计", api04_stats),
        ("API-06 可达性+幂等", api06_accessibility),
        ("API-07 csv", api07_export_csv),
        ("API-07 xlsx", api07_export_xlsx),
        ("API-07 非法 type", api07_export_invalid),
        ("API-08 健康", api08_health),
    ]
    for name, fn in checks:
        check(name, fn)

    elapsed = time.time() - started
    detail = f"{len(PASSES)} pass"
    if SKIPS:
        detail += f", {len(SKIPS)} skip({SKIPS[0]})"
    if FAILS:
        print(f"CHECK CHK-API FAIL {len(FAILS)} failed: {FAILS[0][:120]} | 详见 {LOG}")
        return 1
    print(f"CHECK CHK-API PASS {detail}, {elapsed:.1f}s")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except urllib.error.URLError as e:
        print(f"CHECK CHK-API FAIL 服务不可用（{BASE}）：{e} | 详见 {LOG}")
        sys.exit(2)
