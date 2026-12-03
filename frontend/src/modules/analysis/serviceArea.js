/**
 * 网络服务区分析模块（T-050 / FR-M4-02）
 * 依据：SPEC/01-requirements.md FR-M4-02, SPEC/03-api-contract.md §7 (API-05)
 */
import * as turf from '@turf/turf'
import { fetchServiceArea } from '@/api/analysis'
import { getMap } from '@/core/mapInstance'

/** 阈值配色方案：阈值越小颜色越深（FR-M4-02 规则 2） */
export const THRESHOLD_COLORS = {
  5: '#1e40af', // 深蓝 (5 分钟)
  10: '#3b82f6', // 中蓝 (10 分钟)
  15: '#93c5fd', // 浅蓝 (15 分钟)
}

/**
 * 按"顶层逗号"切分 WKT 片段：括号深度为 0 的逗号才是分隔符。
 * @param {string} text
 * @returns {string[]}
 */
function splitTopLevel(text) {
  const parts = []
  let depth = 0
  let buf = ''
  for (const ch of text) {
    if (ch === '(') depth += 1
    else if (ch === ')') depth -= 1
    if (ch === ',' && depth === 0) {
      parts.push(buf)
      buf = ''
    } else {
      buf += ch
    }
  }
  if (buf.trim()) parts.push(buf)
  return parts.map((s) => s.trim()).filter(Boolean)
}

/** 去掉首尾各一个括号 */
function unwrapParens(text) {
  const t = text.trim()
  return t.startsWith('(') && t.endsWith(')') ? t.slice(1, -1).trim() : t
}

/**
 * "x y, x y" → [[x,y], ...]，丢弃解析不出数值或超出经纬度范围的点。
 * @param {string} text
 * @returns {number[][]}
 */
function parseRing(text) {
  return text
    .split(',')
    .map((pair) => pair.trim().split(/\s+/).map(Number))
    .filter(([x, y]) => Number.isFinite(x) && Number.isFinite(y) && Math.abs(x) <= 180 && Math.abs(y) <= 90)
}

/**
 * 将 WKT (POLYGON / MULTIPOLYGON) 解析为 GeoJSON Geometry。
 *
 * 2026-12-02 修正：原实现用 slice(1,-1) + 正则切割，把 MULTIPOLYGON 的括号层级
 * 多剥了一层，坐标被解析成 NaN，Leaflet 抛 "Invalid LatLng object"。
 * 现改为按括号深度逐层切分，Polygon/MultiPolygon 共用一套逻辑。
 * @param {string} wkt
 * @returns {object|null}
 */
export function parseWktGeometry(wkt) {
  if (typeof wkt !== 'string') return null
  // 去掉 "SRID=4490;" 前缀与 "POLYGON Z" 这类维度声明
  let text = wkt.trim().replace(/^SRID=\d+;/i, '').trim()
  const upper = text.toUpperCase()
  const type = upper.startsWith('MULTIPOLYGON')
    ? 'MultiPolygon'
    : upper.startsWith('POLYGON')
      ? 'Polygon'
      : null
  if (!type) return null
  text = text.replace(/^[A-Z]+\s*(ZM|Z|M)?\s*/i, '') // 去掉类型名（含 Z/M 维度声明）
  const start = text.indexOf('(')
  const end = text.lastIndexOf(')')
  if (start < 0 || end <= start) return null
  const body = text.slice(start + 1, end)
  if (type === 'Polygon') {
    const rings = splitTopLevel(body).map((ring) => parseRing(unwrapParens(ring))).filter((r) => r.length >= 3)
    return rings.length ? { type, coordinates: rings } : null
  }
  const polygons = splitTopLevel(body)
    .map((poly) => splitTopLevel(unwrapParens(poly)).map((ring) => parseRing(unwrapParens(ring))).filter((r) => r.length >= 3))
    .filter((rings) => rings.length > 0)
  return polygons.length ? { type, coordinates: polygons } : null
}

/**
 * 计算几何对象的圆度（紧凑度）：4 * PI * Area / Perimeter^2
 * @param {object} featureOrGeometry Turf Feature 或 GeoJSON Geometry
 * @returns {number} 圆度数值（正圆为 1.0）
 */
export function calculateCircularity(featureOrGeometry) {
  const feat =
    featureOrGeometry.type === 'Feature'
      ? featureOrGeometry
      : turf.feature(featureOrGeometry)

  const a = turf.area(feat)
  if (a <= 0) return 0

  let perimeter = 0
  const lines = turf.polygonToLine(feat)
  if (lines.type === 'FeatureCollection') {
    lines.features.forEach((f) => {
      perimeter += turf.length(f, { units: 'meters' })
    })
  } else {
    perimeter = turf.length(lines, { units: 'meters' })
  }

  if (perimeter <= 0) return 0
  return (4 * Math.PI * a) / (perimeter * perimeter)
}

/**
 * 判断几何是否非圆形（AC-M4-02-2：圆度 < 0.95）
 * @param {object} featureOrGeometry
 * @returns {boolean}
 */
export function isNonCircular(featureOrGeometry) {
  return calculateCircularity(featureOrGeometry) < 0.95
}

/**
 * 执行网络服务区分析
 * @param {object} params
 * @param {string} params.categoryL2 设施中类（必填）
 * @param {string} params.travelMode 'WALK' | 'DRIVE'（必填）
 * @param {number[]} params.thresholds 阈值列表 [5, 10, 15]（必填）
 * @param {string} [params.districtCode] 限定行政区
 * @param {boolean} [params.dissolve=true] 是否融合
 * @returns {Promise<object>} 规范化后的服务区分析结果
 */
export async function runServiceArea(params) {
  const data = await fetchServiceArea(params)
  const areas = (data.areas || []).map((area) => {
    const geometry = area.geomWkt ? parseWktGeometry(area.geomWkt) : null
    const feature = geometry
      ? turf.feature(geometry, {
          threshold: area.threshold,
          coveredCommunityCount: area.coveredCommunityCount,
        })
      : null

    const areaM2 = geometry ? turf.area(geometry) : 0
    const circularity = geometry ? calculateCircularity(geometry) : 0

    return {
      threshold: area.threshold,
      coveredCommunityCount: area.coveredCommunityCount,
      areaM2,
      circularity,
      isNonCircular: circularity < 0.95,
      feature,
      geomWkt: area.geomWkt,
    }
  })

  // 按阈值升序排列
  areas.sort((a, b) => a.threshold - b.threshold)

  // 统计未覆盖小区数与清单（FR-M4-02 规则 4）
  const totalCommunity = data.summary?.totalCommunity ?? 0
  const uncoveredList = data.summary?.uncoveredCommunities ?? []

  return {
    taskId: data.taskId,
    elapsedMs: data.elapsedMs,
    areas,
    summary: {
      totalCommunity,
      uncoveredCount: totalCommunity - (areas[areas.length - 1]?.coveredCommunityCount || 0),
      uncoveredCommunities: uncoveredList,
    },
  }
}

/**
 * 判断"我的位置"是否落在服务区范围内。
 * 服务区仍按契约由后端以设施点为起点计算，这里只回答居民最关心的那句：
 * "我选的这个位置，在不在 15 分钟步行覆盖圈里"。
 * @param {object} serviceAreaResult runServiceArea 的返回
 * @param {{lon: number, lat: number}} point 用户选点
 * @param {number} [threshold] 指定阈值，缺省取最大阈值（覆盖范围最大的一圈）
 * @returns {{covered: boolean, threshold: number|null}}
 */
export function isPointInAreas(serviceAreaResult, point, threshold) {
  const areas = (serviceAreaResult && serviceAreaResult.areas) || []
  if (!point || !Number.isFinite(point.lon) || !Number.isFinite(point.lat) || areas.length === 0) {
    return { covered: false, threshold: null }
  }
  const target =
    threshold === undefined || threshold === null
      ? areas[areas.length - 1]
      : areas.find((area) => area.threshold === threshold)
  if (!target || !target.feature) {
    return { covered: false, threshold: null }
  }
  const pt = turf.point([point.lon, point.lat])
  return { covered: turf.booleanPointInPolygon(pt, target.feature), threshold: target.threshold }
}

/**
 * 渲染服务区多边形图层至地图（分层渲染，小阈值在上/深色，大阈值在下/浅色）
 * @param {object} serviceAreaResult runServiceArea 的结果
 * @param {object} [options]
 * @returns {object|null} Leaflet LayerGroup
 */
export function renderServiceAreaLayer(serviceAreaResult, options = {}) {
  const map = getMap()
  if (!map || !globalThis.L || !serviceAreaResult?.areas) {
    return null
  }

  const group = globalThis.L.layerGroup()
  // 从大阈值到小阈值倒序添加，使小阈值（深色）渲染在上层
  const sorted = [...serviceAreaResult.areas].sort((a, b) => b.threshold - a.threshold)

  sorted.forEach((item) => {
    if (!item.feature) return
    const color = THRESHOLD_COLORS[item.threshold] || '#3b82f6'
    const layer = globalThis.L.geoJSON(item.feature, {
      style: () => ({
        color,
        fillColor: color,
        weight: 1.5,
        fillOpacity: 0.35,
        ...options,
      }),
    })
    group.addLayer(layer)
  })

  group.addTo(map)
  // 服务区面置于设施点/查询高亮之下：否则半透明面会盖住红环，看起来像高亮没了
  group.eachLayer((layer) => {
    if (layer && typeof layer.bringToBack === 'function') {
      layer.bringToBack()
    }
  })
  return group
}
