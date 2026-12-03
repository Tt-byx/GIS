/**
 * 居住点数据层（M4 可达性的空间底座，FR-M4-04 配套可视化）。
 *
 * 为什么单独一层：可达性分数按"居住点"给出（results[].unitCode 即 RES_CODE），
 * 但地图原本只有设施层，用户在图上找不到这些点，看到 score/level 无从对照。
 * 本模块把 3041 个居住小区点画成常驻图层，供用户按需开关。
 *
 * 数据来源：`public/data/residential.json`，由 `data/clean/residential_clean.csv`
 * 裁剪生成（只留 RES_CODE/RES_NAME/POP_EST/LON/LAT）。**不要改成查询 IGServer 第 3 层**：
 * 该图层 `RES_NAME` 字段与 RES_CODE 错位（420107-RES-0001 在库里是"武商MALL·众圆摩尔电影城"，
 * 实际应为"红卫路·锦绣居"），画出来名字全是 POI；CSV 才是与分析同源的权威数据。
 */
import { getMap } from '@/core/mapInstance'
import { registerLayer, removeFromMap } from '@/core/layerRegistry'
import { useMapStore } from '@/stores/mapStore'

/** 图层登记 id（与 mapStore 图层树条目一致） */
export const RESIDENTIAL_LAYER_ID = 'residential'

/** 点位数据地址（静态资源，随前端一起构建） */
const DATA_URL = '/data/residential.json'

/** 点半径（px）：略大于设施符号，绿点要能从五类符号里跳出来 */
const DOT_RADIUS = 4.5

/**
 * 居住点配色：亮绿 + 深绿描边。
 * 为什么不直接用 `CATEGORY_SYMBOLS.COM.color`（#10B981）：社区服务设施已经是那个绿，
 * 两者叠在一起分不清。这里取更亮的一档（#22C55E）并把半径放大，靠明度与尺寸拉开层次；
 * 形状上也天然有别——设施是五边形，居住点是圆点。
 */
const DOT_FILL = '#22C55E'
const DOT_STROKE = '#15803D'

/** @type {Array<object> | null} 已加载的居住点（供后续复用，避免重复请求） */
let residentialCache = null

/**
 * 解析原始点位数组为标准结构。
 * @param {Array<{c: string, n: string, p: number, x: number, y: number}>} raw
 * @returns {Array<{code: string, name: string, population: number, lon: number, lat: number}>}
 */
export function normalizeResidential(raw) {
  if (!Array.isArray(raw)) return []
  return raw
    .filter((item) => Number.isFinite(Number(item.x)) && Number.isFinite(Number(item.y)))
    .map((item) => ({
      code: String(item.c || ''),
      name: String(item.n || ''),
      population: Number(item.p) || 0,
      lon: Number(item.x),
      lat: Number(item.y),
    }))
}

/**
 * 拉取居住点（会话内只请求一次）。
 * @returns {Promise<Array<object>>}
 */
export async function fetchResidentialPoints() {
  if (residentialCache) return residentialCache
  const response = await fetch(DATA_URL)
  if (!response.ok) {
    throw new Error(`居住点数据加载失败：HTTP ${response.status}`)
  }
  residentialCache = normalizeResidential(await response.json())
  return residentialCache
}

/**
 * 创建居住点图层并登记（幂等：重复调用先移除旧层）。
 * @param {Array<object>} points normalizeResidential 的输出
 * @returns {object} Leaflet 图层
 */
export function buildResidentialLayer(points) {
  const map = getMap()
  if (!map) {
    throw new Error('地图尚未初始化，无法创建居住点图层')
  }
  removeFromMap(RESIDENTIAL_LAYER_ID)

  const features = points.map((item) => ({
    type: 'Feature',
    properties: item,
    geometry: { type: 'Point', coordinates: [item.lon, item.lat] },
  }))

  const layer = L.geoJSON(
    { type: 'FeatureCollection', features },
    {
      pointToLayer: (feature, latlng) => L.circleMarker(latlng, {
        radius: DOT_RADIUS,
        color: DOT_STROKE,
        weight: 1.5,
        fillColor: DOT_FILL,
        fillOpacity: 0.85,
        opacity: 1,
      }).bindPopup(
        `<b>${feature.properties.name || feature.properties.code}</b><br/>`
        + `人口估算：${feature.properties.population} 人<br/>`
        + `<span style="color:#888">${feature.properties.code}</span>`,
      ),
      interactive: true,
    },
  )

  layer.addTo(map)
  registerLayer(RESIDENTIAL_LAYER_ID, layer)
  return layer
}

/**
 * 按 store 中的可见性装载居住点图层（初始化时调用一次）。
 * 默认不可见：3041 个点在 zoom 11 会糊成一片，由用户按需打开。
 * 注意读 store 而不是写死 false——加载是异步的，用户可能已经先勾选了。
 * @returns {Promise<object | null>} 图层创建失败返回 null（不阻断主流程）
 */
export async function loadResidentialLayer() {
  try {
    const points = await fetchResidentialPoints()
    const layer = buildResidentialLayer(points)
    const map = getMap()
    const store = useMapStore()
    const item = store.getLayerById(RESIDENTIAL_LAYER_ID)
    if (map && item && !item.visible) {
      map.removeLayer(layer)
    }
    return layer
  } catch (err) {
    console.warn('居住点图层加载失败（不阻断主流程）', err)
    return null
  }
}

/**
 * 清空缓存与图层（测试/整体重置用）。
 * @returns {void}
 */
export function clearResidentialLayer() {
  removeFromMap(RESIDENTIAL_LAYER_ID)
  residentialCache = null
}

export default {
  RESIDENTIAL_LAYER_ID,
  normalizeResidential,
  fetchResidentialPoints,
  buildResidentialLayer,
  loadResidentialLayer,
  clearResidentialLayer,
}
