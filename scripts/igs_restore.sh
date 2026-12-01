#!/usr/bin/env bash
# =============================================================================
# IGServer 服务恢复脚本（D-2 / D-5 的脚本化应对）
#
# 背景（2026-12-01 实测修正）：服务记录与数据源挂载**都是持久化的**。
#   - 服务发布记录存在 igserver_data.db 的 service 表；
#   - GDB 数据源挂载（GDBP://MapGisLocal/wh_facility）同样落盘，重启后仍在。
# 重启（Restart-Service）后实测数据源列表、服务、查询、瓦片全部保持可用。
#
# 真正会出问题的是**加载时序**，而不是「重启丢挂载」：
#   发布服务时若数据源尚未 attach，服务会按 mapx 加载出空图层并被缓存，
#   表现为 extent 全 0、fields 为 0、查询报「值不能为 null。参数名: key」
#   （GetEpsgNo 取到 null）。此时**补 attach 后必须重启服务**才会重新加载。
#
# 因此本脚本的定位是「一键健康巡检 + 补齐」：先确保数据源在，再确认服务在，
# 最后用 extent/fields/count 判断图层是否真的加载成功；不成就提示重启刷新。
#
# 用法：
#   bash scripts/igs_restore.sh            # 检查并修复，幂等
#   bash scripts/igs_restore.sh --check    # 只检查不修改
#
# 退出码：0 全部就绪 / 1 仍有未恢复项
# =============================================================================
set -uo pipefail

IGS="${IGS_BASE:-http://localhost:6163}"
MGR="${MGR_BASE:-http://localhost:9999}"
REPO="$(cd "$(dirname "$0")/.." && pwd)"

MAP_SVC="wh_facility_main"
TILE_SVC="wh_facility_tile"
EXPECT_COUNT="${EXPECT_COUNT:-5534}"

ADMIN_USER="${MANAGER_USER:-admin}"
ADMIN_PASS="${MANAGER_PASS:-sa.mapgis}"
# Manager 前端用 AES-128-ECB 加密密码，key 是这 16 个 ASCII 字符本身（不是 8 字节二进制）
AES_KEY_HEX="$(printf '313233343536373a' | xxd -p)"

CHECK_ONLY=0
[ "${1:-}" = "--check" ] && CHECK_ONLY=1

JAR="$(mktemp)"
trap 'rm -f "$JAR"' EXIT

pass=0; fail=0
ok()   { echo "  [OK]   $*"; pass=$((pass+1)); }
bad()  { echo "  [FAIL] $*"; fail=$((fail+1)); }
info() { echo "  [..]   $*"; }

# ---------------------------------------------------------------- 探活
igs_alive() { [ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' "$IGS/igs/rest/mrcs/datasource?f=json")" = "200" ]; }

echo "== IGServer 服务恢复 ($IGS) =="
if ! igs_alive; then
  echo "  [FAIL] IGServer 未就绪，请先启动服务：Restart-Service 'IGS Service'"
  exit 1
fi
ok "IGServer 存活"

# ---------------------------------------------------------------- 1. 数据源挂载
GDB_WIN="$(cygpath -w "$REPO/data/gdb/wh_facility.hdf" 2>/dev/null || echo "$REPO/data/gdb/wh_facility.hdf")"
has_ds() { curl -s -m 8 "$IGS/igs/rest/mrcs/datasource/MapGISLocal?f=json" | grep -q "\"wh_facility\""; }

if has_ds; then
  ok "数据源 wh_facility 已挂载"
else
  if [ "$CHECK_ONLY" = "1" ]; then
    bad "数据源 wh_facility 缺失（重启后必丢，需重新 attach）"
  else
    info "挂载数据源：$GDB_WIN"
    r=$(curl -s -m 60 -G "$IGS/igs/rest/mrcs/gdb/attach/wh_facility" \
          --data-urlencode "gdbSvrName=MapGISLocal" \
          --data-urlencode "path=$GDB_WIN")
    if has_ds; then ok "数据源已挂载（attach 返回 $r）"; else bad "数据源挂载失败（attach 返回 $r）"; fi
  fi
fi

# ---------------------------------------------------------------- 2. 服务记录
login() {
  local enc
  enc="$(printf '%s' "$ADMIN_PASS" | openssl enc -aes-128-ecb -K "$AES_KEY_HEX" -base64 2>/dev/null)"
  curl -s -m 20 -c "$JAR" -X POST "$MGR/manager/user/login" \
    -H "Content-Type: application/x-www-form-urlencoded" \
    --data-urlencode "username=$ADMIN_USER" \
    --data-urlencode "password=$enc"
}

publish_doc() {
  local r
  r=$(curl -s -m 120 -b "$JAR" -X POST "$MGR/manager/servicehub/doc/publish" \
        -H "Content-Type: application/x-www-form-urlencoded" \
        --data-urlencode "name=$MAP_SVC" \
        --data-urlencode "path=$(cygpath -w "$REPO/data/mapdoc/wh_facility.mapx" 2>/dev/null || echo "$REPO/data/mapdoc/wh_facility.mapx")")
  echo "$r"
}

publish_tile() {
  local r
  r=$(curl -s -m 180 -b "$JAR" -X POST "$MGR/manager/servicehub/tile/publish" \
        -H "Content-Type: application/x-www-form-urlencoded" \
        --data-urlencode "name=$TILE_SVC" \
        --data-urlencode "type=5" \
        --data-urlencode "path=$(cygpath -w "$REPO/data/tiles/wh_facility.mut" 2>/dev/null || echo "$REPO/data/tiles/wh_facility.mut")")
  echo "$r"
}

docs_has() { curl -s -m 10 "$IGS/igs/rest/mrcs/docs" | grep -q "\"$1\""; }

NEED_LOGIN=0
docs_has "$MAP_SVC" || NEED_LOGIN=1
[ "$(curl -s -m 10 -o /dev/null -w '%{http_code}' "$IGS/igs/rest/mrms/info/$TILE_SVC")" = "200" ] || NEED_LOGIN=1

if [ "$NEED_LOGIN" = "1" ] && [ "$CHECK_ONLY" = "0" ]; then
  info "登录 Manager 以补发服务"
  lr="$(login)"
  case "$lr" in
    *'"code":1'*) ;;
    *) bad "Manager 登录失败：$lr";;
  esac
fi

if docs_has "$MAP_SVC"; then
  ok "地图服务 $MAP_SVC 已发布"
elif [ "$CHECK_ONLY" = "1" ]; then
  bad "地图服务 $MAP_SVC 未发布"
else
  r="$(publish_doc)"
  case "$r" in
    *'"code":1'*|*'已存在'*) ok "地图服务已发布（$r）";;
    *) bad "地图服务发布失败：$r";;
  esac
fi

if [ "$(curl -s -m 10 -o /dev/null -w '%{http_code}' "$IGS/igs/rest/mrms/info/$TILE_SVC")" = "200" ]; then
  ok "瓦片服务 $TILE_SVC 已发布"
elif [ "$CHECK_ONLY" = "1" ]; then
  bad "瓦片服务 $TILE_SVC 未发布"
else
  r="$(publish_tile)"
  case "$r" in
    *'"code":1'*|*'已存在'*) ok "瓦片服务已发布（$r）";;
    *) bad "瓦片服务发布失败：$r";;
  esac
fi

# 要素端点：与后端 igs.featureEndpoint 保持一致，默认 map（见 backend/application.yml）。
# 10.7.10.10 的 FeatureServer 多字段 outFields 一律 400，故默认链路走 MapServer；
# 需要按老路径巡检时设 IGS_FEATURE_ENDPOINT=feature。
FEATURE_EP="${IGS_FEATURE_ENDPOINT:-map}"
case "$FEATURE_EP" in
  feature) LAYER_URL="$IGS/igs/rest/services/$MAP_SVC/FeatureServer/0" ;;
  *)       LAYER_URL="$IGS/igs/rest/services/$MAP_SVC/MapServer/0" ;;
esac

# ---------------------------------------------------------------- 3. 图层加载状态
# extent 全 0 / fields 为 0 是「服务在数据源就绪前加载」的典型特征（见头注释）
META="$(curl -s -m 30 "$LAYER_URL?f=json" | tr -d '\r')"
EXT="$(printf '%s' "$META" | grep -oE '"xmin":[-0-9.]+' | head -1 | cut -d: -f2)"
NFL="$(printf '%s' "$META" | grep -oE '"name":"' | wc -l | tr -d ' ')"
if [ -n "$EXT" ] && [ "$EXT" != "0" ] && [ "$EXT" != "0.0" ] && [ "${NFL:-0}" -ge 20 ]; then
  ok "图层已加载（$FEATURE_EP）：xmin=$EXT，字段数 $NFL"
else
  bad "图层未正确加载（$FEATURE_EP）：xmin=${EXT:-<空>}，字段数 ${NFL:-0}"
  if [ "$CHECK_ONLY" = "0" ]; then
    cat <<'TIP'
         典型原因：发布服务时数据源尚不存在，服务缓存了空图层。
         处理：确认数据源已 attach → Restart-Service "IGS Service" → 等 ~30s 再跑本脚本。
TIP
  fi
fi

# ---------------------------------------------------------------- 4. 端到端验证
COUNT="$(curl -s -m 60 "$LAYER_URL/query?where=1%3D1&returnCountOnly=true&f=json" | tr -d '\r' | grep -oE '"count":[0-9]+' | cut -d: -f2)"
if [ "$COUNT" = "$EXPECT_COUNT" ]; then
  ok "要素查询可用：count=$EXPECT_COUNT"
else
  bad "要素查询异常：count=${COUNT:-<空>}（期望 $EXPECT_COUNT）"
fi

TS="$(curl -s -m 30 -o /dev/null -w '%{http_code}:%{size_download}' "$IGS/igs/rest/mrms/tile/$TILE_SVC/10/420/836")"
if [ "${TS%%:*}" = "200" ]; then ok "瓦片可取：10/420/836 → ${TS##*:} B"; else bad "瓦片不可取：$TS"; fi

echo
echo "== 结果：$pass 项通过，$fail 项失败 =="
[ "$fail" -eq 0 ] || exit 1
