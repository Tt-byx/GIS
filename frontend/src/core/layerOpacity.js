/**
 * 图层透明度工具（T-042 / FR-M1-05 处理规则 3；缺陷 D-1）。
 *
 * 为什么单独抽一层：Leaflet 只有部分图层自带 `setOpacity`（`TileLayer`/`Marker`/`ImageOverlay`），
 * 而设施点图层是 `L.geoJSON` 生成的 `FeatureGroup`——它只有 `setStyle`，**没有** `setOpacity`。
 * 原先 `changeOpacity`/`enterCompare`/`highlightCategory` 都写的是
 * `typeof layer.setOpacity === 'function' ? layer.setOpacity(v) : layer.options.opacity = v`，
 * 后一个分支只是改了 options 字段，不会重绘任何东西，于是"滑块数值在动、地图没有变化"。
 *
 * 本模块把"给任意图层设透明度"收敛成唯一入口，按能力从强到弱依次尝试：
 * `setOpacity` → 逐子图层递归 → `setStyle` → `options` 兜底。
 *
 * 为什么放 core 而不是 modules：AR-14 禁止 `modules/A` 引用 `modules/B`，
 * 而 map-base（图层控制）、theme-viz（对比/图表联动）都要用同一套降级逻辑，
 * 收敛到 `core/` 才能既复用又不破依赖矩阵。
 * 纯函数、零依赖，便于单测（`src/core/__tests__/layerOpacity.spec.js`）。
 */

/** 透明度取值域（FR-M1-05 处理规则 3：0–1） */
const OPACITY_MIN = 0
const OPACITY_MAX = 1

/**
 * 归一化透明度：非数值返回 `null`，数值夹到 [0, 1]。
 * @param {number|string} value 原始值
 * @returns {number | null}
 */
export function normalizeOpacity(value) {
  const num = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(num)) {
    return null
  }
  return Math.min(OPACITY_MAX, Math.max(OPACITY_MIN, num))
}

/**
 * 读取图层透明度（无透明度信息的图层返回 `null`）。
 * @param {object} layer Leaflet 图层实例
 * @returns {number | null}
 */
export function readLayerOpacity(layer) {
  if (!layer || !layer.options || typeof layer.options.opacity !== 'number') {
    return null
  }
  return layer.options.opacity
}

/**
 * 把透明度应用到任意图层，兼容 FeatureGroup / GeoJSON / 纯 options 图层。
 * @param {object} layer Leaflet 图层实例
 * @param {number|string} opacity 0..1
 * @returns {boolean} 是否实际生效（true 表示地图会重绘；false 表示只写了状态）
 */
export function applyLayerOpacity(layer, opacity) {
  const value = normalizeOpacity(opacity)
  if (!layer || value === null) {
    return false
  }

  let applied = false

  if (typeof layer.setOpacity === 'function') {
    layer.setOpacity(value)
    applied = true
  } else {
    // FeatureGroup / GeoJSON / LayerGroup：逐子图层递归（设施点图层的子层是 Marker，自带 setOpacity）
    if (typeof layer.eachLayer === 'function') {
      layer.eachLayer((child) => {
        if (child && child !== layer && applyLayerOpacity(child, value)) {
          applied = true
        }
      })
    }
    if (!applied && typeof layer.setStyle === 'function') {
      layer.setStyle({ opacity: value, fillOpacity: value })
      applied = true
    }
  }

  // options 始终同步：它是 Leaflet 的重绘基准，也是快照/回读的唯一稳定来源
  if (layer.options && typeof layer.options === 'object') {
    layer.options.opacity = value
  }

  return applied
}

export default { normalizeOpacity, readLayerOpacity, applyLayerOpacity }
