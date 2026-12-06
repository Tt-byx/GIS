/**
 * 设施点数据层（R4 集成件）：经后端 API-02 全量拉取设施、按五类建分类符号图层并登记。
 *
 * 为什么在 R4：分类符号渲染（FR-M3-01）本就是 R4 的 T-045 产出，且热力/聚合/分级/
 * 图表联动（全部依赖全量点位数据）都是 R4 功能的前置。
 *
 * 图层登记 id 与 R3 图层树/mapStore 约定一致：facility-<大类编码小写>（如 facility-edu）。
 * 登记后 R3 的 LayerTree/layerControl/MapLegend 与 R4 的图表联动自动接管（零胶水）。
 */
import { getMap } from '@/core/mapInstance'
import { registerLayer, removeFromMap } from '@/core/layerRegistry'
import { CATEGORY_SYMBOLS, CATEGORY_ORDER, shapeToHtml } from '@/config/symbols'
import { fetchFacilities } from '@/api/facility'

/** 五类设施图层的登记 id 列表（与 mapStore FACILITY_LAYER_IDS 一致） */
export const FACILITY_LAYER_IDS = CATEGORY_ORDER.map((code) => `facility-${code.toLowerCase()}`)

/** @type {Array<object> | null} 已加载的全量设施（02 §6.2 结构），供热力/聚合/图表复用 */
let facilityCache = null

/** 每页条数（契约上限 200，实测 size>200 直接返回 1002 参数错误） */
const API_PAGE_SIZE = 200
/**
 * 分页并发数。
 *
 * 为什么不能一次全发：5534 条要 28 页，全部并发会瞬间占满后端连接池（Hikari 默认 10），
 * 排在后面的请求等到 30s 超时——2026-12-03 刷新页面时出现"设施点图层加载失败:
 * AxiosError: timeout of 30000ms exceeded"，地图上一个点都没有，就是这个原因。
 * 6 路并发实测 5 批、10~15s 拉完，且不会压垮后端。
 */
const API_CONCURRENCY = 6
/** 单页重试次数（网络抖动时补一次就能救回来，不值得整层失败） */
const API_PAGE_RETRY = 2

/**
 * 单页拉取（失败退避重试）。
 * @param {number} page 页码
 * @returns {Promise<Array<object>>} 该页设施
 */
async function fetchPageWithRetry(page) {
  let lastErr = null
  for (let attempt = 0; attempt <= API_PAGE_RETRY; attempt += 1) {
    try {
      // eslint-disable-next-line no-await-in-loop
      const res = await fetchFacilities({ page, size: API_PAGE_SIZE })
      return res.list || []
    } catch (err) {
      lastErr = err
      if (attempt < API_PAGE_RETRY) {
        // eslint-disable-next-line no-await-in-loop
        await new Promise((resolve) => setTimeout(resolve, 500 * (attempt + 1)))
      }
    }
  }
  throw lastErr
}

/**
 * 经后端 API-02 分页拉全量（契约上限 200/页）。
 *
 * 分批并发而不是一次性全发：一次 28 个请求会打满后端连接池，尾部请求等到 30s 超时，
 * 整层设施数据就没了。单页失败也只丢 200 条并告警，不让整层失败。
 *
 * @returns {Promise<Array<object>>}
 */
async function fetchViaApi() {
  const first = await fetchFacilities({ page: 1, size: API_PAGE_SIZE })
  const total = Number(first.total) || 0
  const out = [...(first.list || [])]
  const pages = Math.max(1, Math.ceil(total / API_PAGE_SIZE))
  if (pages === 1) {
    return out
  }

  const restPages = Array.from({ length: pages - 1 }, (_, i) => i + 2)
  for (let i = 0; i < restPages.length; i += API_CONCURRENCY) {
    const batch = restPages.slice(i, i + API_CONCURRENCY)
    // eslint-disable-next-line no-await-in-loop
    const settled = await Promise.allSettled(batch.map((page) => fetchPageWithRetry(page)))
    settled.forEach((result, index) => {
      if (result.status === 'fulfilled') {
        out.push(...result.value)
      } else {
        console.warn(`设施分页第 ${batch[index]} 页加载失败，本次结果可能不完整`, result.reason)
      }
    })
  }
  return out
}

/**
 * 拉取全部设施并映射为契约结构（02 §6.2）。
 *
 * 只走后端 API-02：起初还想经 zondy 要素服务直连 IGServer，但 `queryFeatures` 传
 * FeatureServer 地址必被 SDK 拒绝（控制台红字"queryFeatures接口不支持传入url取值为
 * .../FeatureServer"），传 MapServer 地址本环境又不回调。这条死路径除了刷红报错没有收益，
 * 2026-12-04 移除；API-02 本身走 IGServer MapServer，少一跳反而更快。
 *
 * @returns {Promise<Array<object>>}
 */
export async function fetchAllFacilities() {
  const raw = await fetchViaApi()
  return raw.filter((item) => Number.isFinite(item.lon) && Number.isFinite(item.lat))
}

/**
 * 按五类创建分类符号图层（FR-M3-01：颜色取 symbols、形状互不相同）并挂到地图。
 * 已存在同名图层时先移除重建（幂等，可整体刷新）。
 * @param {Array<object>} facilities 全量设施（02 §6.2 结构）
 * @returns {{layers: Record<string, object>, counts: Record<string, number>}}
 */
export function buildFacilityLayers(facilities) {
  const map = getMap()
  if (!map) {
    throw new Error('地图尚未初始化，无法创建设施图层')
  }
  const layers = {}
  const counts = {}
  for (const code of CATEGORY_ORDER) {
    const layerId = `facility-${code.toLowerCase()}`
    removeFromMap(layerId)
    const symbol = CATEGORY_SYMBOLS[code]
    const points = facilities
      .filter((item) => item.categoryL1 === code)
      .map((item) => ({
        type: 'Feature',
        properties: { ...item },
        geometry: { type: 'Point', coordinates: [item.lon, item.lat] },
      }))
    counts[code] = points.length
    const paneName = `${layerId}-pane`
    let pane = null
    if (typeof map.getPane === 'function' && typeof map.createPane === 'function') {
      pane = map.getPane(paneName) || map.createPane(paneName)
      pane.style.zIndex = '410'
    }
    const layer = L.geoJSON(
      { type: 'FeatureCollection', features: points },
      {
        pointToLayer: (feature, latlng) =>
          L.marker(latlng, {
            icon: L.divIcon({
              html: shapeToHtml(symbol.shape, symbol.color),
              className: 'facility-symbol-icon',
              iconSize: [14, 14],
            }),
            ...(pane ? { pane: paneName } : {}),
            interactive: false,
            keyboard: false,
          }),
        interactive: false,
      },
    )
    if (pane) {
      layer.setOpacity = (value) => {
        pane.style.opacity = String(value)
        if (layer.options) {
          layer.options.opacity = value
        }
      }
    }
    layer.addTo(map)
    registerLayer(layerId, layer)
    layers[layerId] = layer
  }
  return { layers, counts }
}

/**
 * 加载设施点数据层（全量拉取 + 五层分类符号 + 缓存）。
 * 重复调用先清旧层再重建（幂等）。
 * @returns {Promise<{facilities: Array<object>, layers: Record<string, object>, counts: Record<string, number>}>}
 */
export async function loadFacilityLayers() {
  const facilities = await fetchAllFacilities()
  const { layers, counts } = buildFacilityLayers(facilities)
  facilityCache = facilities
  return { facilities, layers, counts }
}

/**
 * 取已缓存的全量设施（热力/聚合/图表复用，避免重复请求）。
 * @returns {Array<object> | null} 未加载时返回 null
 */
export function getCachedFacilities() {
  return facilityCache
}

/**
 * 清空数据层（连同 5 个设施图层），供测试或整体重置。
 * @returns {void}
 */
export function clearFacilityLayers() {
  for (const layerId of FACILITY_LAYER_IDS) {
    removeFromMap(layerId)
  }
  facilityCache = null
}
