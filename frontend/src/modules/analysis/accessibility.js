/**
 * 2SFCA 可达性分析与可视化模块（T-051 / FR-M4-04）
 * 依据：SPEC/01-requirements.md FR-M4-04, SPEC/03-api-contract.md §8 (API-06)
 */
import * as turf from '@turf/turf'
import { fetchAccessibility } from '@/api/analysis'
import { getMap } from '@/core/mapInstance'

/**
 * 可达性分级配色（绿系 5 级，级别越高越深）。
 *
 * 为什么不用 `CLASS_BREAK_COLORS`（蓝系）：那套色带是 M3 街道/区分级设色专用，
 * 叠加在同为蓝系的底图与设施符号上，可达性点几乎看不出层次；改用绿系后，
 * 「计算范围 = 绿色点」一眼可辨，且图例不涉及本图层（分析不改 legendMode），不会自相矛盾。
 */
export const ACCESS_LEVEL_COLORS = ['#86EFAC', '#4ADE80', '#22C55E', '#16A34A', '#166534']

/** 分级点描边色（深绿，压住亮色填充的边缘） */
const DOT_STROKE = '#14532D'

/** 合法阈值下拉选项（FR-M4-04 规则 5 / DoD 3：仅 5/10/15 三项） */
export const VALID_THRESHOLDS = [5, 10, 15]

/** 衰减函数类型 */
export const DECAY_TYPES = ['GAUSSIAN', 'LINEAR', 'BINARY']

/** OD 矩阵缺失时的降级提示文案（FR-M4-04 处理规则 6 / AC-M4-04-4） */
export const FALLBACK_OD_MESSAGE = '可达性分析未就绪，请联系管理员生成 OD 矩阵'

/**
 * 将 breaks 数组转换为图例区间文本标签
 * @param {number[]} breaks 长度为 6 的数值断点
 * @returns {string[]} 5 个分级文本
 */
export function formatBreakLabels(breaks = []) {
  if (!Array.isArray(breaks) || breaks.length < 2) return []
  const labels = []
  for (let i = 0; i < breaks.length - 1; i++) {
    const from = Number(breaks[i]).toFixed(4)
    const to = Number(breaks[i + 1]).toFixed(4)
    labels.push(`${from} ~ ${to}`)
  }
  return labels
}

/**
 * 运行 2SFCA 可达性分析
 *
 * 请求体严格按契约 §8 只发 6 个字段（categoryL2 / thresholdMinutes / decay /
 * capacityField / districtCode / bbox）。categoryL1 只是本地展示用的类目标签，契约里没有这个
 * 入参，绝不能塞进请求体——多了后端虽会忽略，但会让「前端发的」和「契约写的」漂移。
 *
 * @param {object} params
 * @param {string} [params.categoryL1='MED'] 设施大类编码（仅本地展示，不发请求）
 * @param {string} [params.categoryL2='CHC'] 设施中类编码
 * @param {number} [params.thresholdMinutes=15] 阈值分钟数 (5/10/15)
 * @param {string} [params.decay='GAUSSIAN'] 衰减函数类型 GAUSSIAN/LINEAR/BINARY
 * @param {string} [params.capacityField] 规模字段，契约默认 CAPACITY
 * @param {string} [params.districtCode] 限定行政区
 * @param {string} [params.bbox] 地图框选范围 "minLon,minLat,maxLon,maxLat"（与区取交集）
 * @returns {Promise<object>} 分析结果与面板统计对象
 */
export async function runAccessibility({
  categoryL1 = 'MED',
  categoryL2 = 'CHC',
  thresholdMinutes = 15,
  decay = 'GAUSSIAN',
  capacityField,
  districtCode,
  bbox,
} = {}) {
  // 校验阈值是否合法（DoD 3）
  const numThreshold = Number(thresholdMinutes)
  if (!VALID_THRESHOLDS.includes(numThreshold)) {
    throw new Error(`非法阈值: ${thresholdMinutes}，仅允许 5/10/15 分钟`)
  }

  try {
    // 字段名一律用契约名：threshold/decayType 是旧拼写，后端已不再兼容
    const payload = {
      categoryL2,
      thresholdMinutes: numThreshold,
      decay,
    }
    if (capacityField) payload.capacityField = capacityField
    if (districtCode) payload.districtCode = districtCode
    if (bbox) payload.bbox = bbox

    const data = await fetchAccessibility(payload)

    const breaks = data.breaks || []
    const classCount = Math.max(0, breaks.length - 1)
    const breakLabels = formatBreakLabels(breaks)

    // 构建 GeoJSON FeatureCollection
    const features = (data.results || []).map((item) => {
      const level = Number(item.level ?? 1)
      const clampedLevel = Math.min(Math.max(level, 1), 5)
      return turf.point([item.lon, item.lat], {
        unitCode: item.unitCode,
        unitName: item.unitName,
        score: item.score,
        level: clampedLevel,
        color: ACCESS_LEVEL_COLORS[clampedLevel - 1],
      })
    })
    const featureCollection = turf.featureCollection(features)

    return {
      success: true,
      taskId: data.taskId,
      elapsedMs: data.elapsedMs,
      decay: data.decay || decay,
      thresholdMinutes: numThreshold,
      categoryL1,
      categoryL2,
      createdAt: new Date().toISOString(),
      breaks,
      breakLabels,
      classCount,
      stats: {
        min: data.stats?.min ?? 0,
        max: data.stats?.max ?? 0,
        mean: data.stats?.mean ?? 0,
        p50: data.stats?.p50 ?? 0,
        capacityFallback: Boolean(data.stats?.capacityFallback),
      },
      results: data.results || [],
      featureCollection,
    }
  } catch (error) {
    // 捕获 OD 缺失等异常，返回降级提示（AC-M4-04-4）
    return {
      success: false,
      message: FALLBACK_OD_MESSAGE,
      errorDetail: error.message,
      breaks: [],
      breakLabels: [],
      classCount: 0,
      stats: { min: 0, max: 0, mean: 0, p50: 0 },
      results: [],
      featureCollection: turf.featureCollection([]),
    }
  }
}

/**
 * 取离"我的位置"最近的居住点分级结果，回答"我家这里的可达性怎么样"。
 * @param {object} accessibilityResult runAccessibility 的返回
 * @param {{lon: number, lat: number}} point 用户选点
 * @returns {(object & {distanceM: number}) | null}
 */
export function nearestResult(accessibilityResult, point) {
  const list = (accessibilityResult && accessibilityResult.results) || []
  if (!point || !Number.isFinite(point.lon) || !Number.isFinite(point.lat)) {
    return null
  }
  const origin = turf.point([point.lon, point.lat])
  let best = null
  let bestMeters = Infinity
  for (const item of list) {
    if (!Number.isFinite(item.lon) || !Number.isFinite(item.lat)) {
      continue
    }
    const meters = turf.distance(origin, turf.point([item.lon, item.lat]), { units: 'meters' })
    if (meters < bestMeters) {
      bestMeters = meters
      best = item
    }
  }
  return best ? { ...best, distanceM: Math.round(bestMeters) } : null
}

/**
 * 渲染可达性分级点图层（半径随 level 递增，采用分级色带）
 * @param {object} accessibilityResult runAccessibility 的返回结果
 * @returns {object|null} Leaflet LayerGroup
 */
export function renderAccessibilityLayer(accessibilityResult) {
  const map = getMap()
  if (!map || !globalThis.L || !accessibilityResult?.results) {
    return null
  }

  const group = globalThis.L.layerGroup()
  const results = accessibilityResult.results || []

  results.forEach((item) => {
    const level = Number(item.level ?? 1)
    const clampedLevel = Math.min(Math.max(level, 1), 5)
    const color = ACCESS_LEVEL_COLORS[clampedLevel - 1]
    // 绿色高亮：半径随 level 递增（7/9/11/13/15），比居住点底图（4.5）明显大一档，
    // 既表示分级，也让"这次参与计算的居住点"从底图上跳出来
    const radius = 5 + clampedLevel * 2

    const marker = globalThis.L.circleMarker([item.lat, item.lon], {
      radius,
      color: DOT_STROKE,
      weight: 1.5,
      fillColor: color,
      fillOpacity: 0.9,
    })

    if (item.unitName) {
      marker.bindPopup(`<b>${item.unitName}</b><br/>得分: ${item.score}<br/>分级: ${clampedLevel}`)
    }

    group.addLayer(marker)
  })

  group.addTo(map)
  return group
}
