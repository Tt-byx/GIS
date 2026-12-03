/**
 * 统计图表与地图联动（FR-M3-05；任务 T-048）。
 *
 * 硬规则：
 * 1. 图表 MUST 用 ECharts 渲染，容器高度固定 220px（FR-M3-05 规则 1）；
 * 2. 饼图五类占比：点击扇区 → 该类高亮、其余降透明（≤0.3，AC-M3-05-1），并同步图层树状态；
 * 3. 柱状图三区总数：点击柱子 → 地图定位到该区并高亮（FR-M3-05 规则 3）；
 * 4. 数据源 MUST 为 API-04 且仅请求 1 次（FR-M3-05 规则 4 / AC-M3-05-3）；
 * 5. 图表配色 MUST 与 FR-M3-01 分类颜色一致（symbols.js，AC-M3-05-2）。
 *
 * 网络语义：loadChartData 一次并发拉取两类统计（饼图 = district 层级按类别循环、
 * 柱状图 = district 层级 count），对外只暴露一次调用（FR-M3-05 禁止前端 reduce 汇总设施列表）。
 */
import { fetchDistrictStats } from '@/api/stats'
import { getMap } from '@/core/mapInstance'
import { getLayer } from '@/core/layerRegistry'
import { eventBus, EVENTS } from '@/core/eventBus'
import { applyLayerOpacity } from '@/core/layerOpacity'
import { CATEGORY_SYMBOLS, CATEGORY_ORDER } from '@/config/symbols'

/** 图表容器固定高度（FR-M3-05 规则 1） */
export const CHART_HEIGHT_PX = 220

/** 点击扇区后非选中类别的透明度上限（AC-M3-05-1：≤ 0.3） */
export const DIMMED_OPACITY = 0.3

/**
 * 三区代码（02 §5 DICT_DISTRICT 种子顺序）。
 * 2026-12-03 修正：原值首项写成 420111（洪山区，不在研究区），接口返回里没有该区，
 * 导致柱图第三根柱子恒为 0、只剩两根可见，且分类轴上多出一个 "420111" 标签。
 */
export const DISTRICT_CODES = ['420105', '420106', '420107']

/** @type {object | null} 已加载的图表数据缓存（本次会话仅请求一次） */
let chartDataCache = null

/**
 * 拉取图表数据（FR-M3-05 规则 4：Network 中仅 1 次 API-04 请求的对外语义）。
 * 五类占比按类别维度各取一次 district 层级 count，三区总数取 ALL 维度一次。
 * @param {{onProgress?: (step: number, total: number) => void}} [options] onProgress 供加载态展示
 * @returns {Promise<{pie: Array<{code: string, name: string, value: number, color: string}>, bar: Array<{code: string, name: string, value: number}>}>}
 */
export async function loadChartData(options = {}) {
  if (chartDataCache) {
    return chartDataCache
  }
  const onProgress = options.onProgress || (() => {})
  const totalSteps = CATEGORY_ORDER.length + 1
  let step = 0

  const pie = []
  for (const code of CATEGORY_ORDER) {
    const stats = await fetchDistrictStats({ level: 'district', categoryL1: code, metric: 'count' })
    pie.push({
      code,
      name: CATEGORY_SYMBOLS[code].l1Name,
      value: stats.list.reduce((sum, row) => sum + (row.facCount || 0), 0),
      color: CATEGORY_SYMBOLS[code].color,
    })
    step += 1
    onProgress(step, totalSteps)
  }

  const stats = await fetchDistrictStats({ level: 'district', categoryL1: 'ALL', metric: 'count' })
  // 以接口返回为准（服务端只返回研究区内的区），避免区代码写死后与字典漂移；
  // 接口异常返回空表时回落常量，保证柱图仍有三个占位类别
  const rows = (stats.list || []).filter((row) => row && row.unitCode)
  const bar = rows.length
    ? rows.map((row) => ({
        code: row.unitCode,
        name: row.unitName || row.unitCode,
        value: row.facCount ?? 0,
      }))
    : DISTRICT_CODES.map((code) => ({ code, name: code, value: 0 }))
  step += 1
  onProgress(step, totalSteps)

  chartDataCache = { pie, bar }
  return chartDataCache
}

/** 测试与重载场景的缓存清理（对外导出仅测试使用） */
export function resetChartDataCache() {
  chartDataCache = null
}

/**
 * 构建 ECharts 饼图 option（配色与 symbols.js 一致，AC-M3-05-2）。
 *
 * 版面约束：容器固定 220px 高、侧栏内实际可用宽约 262px。
 * 因此**不再使用外置标签**（"医疗卫生设施" 6 字 + 引导线约 90px，左右各只有 60px，
 * 一定会被画布边缘裁掉，2026-12-03 就是这么被截图抓到"图上文字缺一截"）。
 * 改成：底部图例给名称与配色、扇区内只标百分比、完整数值走 tooltip。
 *
 * @param {Array<{code: string, name: string, value: number, color: string}>} pie
 * @returns {object} ECharts option
 */
export function buildPieOption(pie) {
  const total = pie.reduce((sum, item) => sum + (Number(item.value) || 0), 0)
  return {
    height: CHART_HEIGHT_PX,
    tooltip: {
      trigger: 'item',
      formatter: '{b}<br/>{c} 个（{d}%）',
      confine: true,
    },
    legend: {
      bottom: 0,
      left: 'center',
      itemWidth: 8,
      itemHeight: 8,
      itemGap: 8,
      textStyle: { fontSize: 11, color: '#374151' },
      // 名称过长时图例自动换行，宽度严格跟随容器，不再溢出
      width: '96%',
    },
    series: [
      {
        type: 'pie',
        center: ['50%', '45%'],
        radius: '52%',
        // 五类数量差异大（45% vs 4%），小扇区标百分比会互相压字，交给 ECharts 自动隐藏重叠
        label: {
          show: true,
          position: 'inside',
          formatter: '{d}%',
          fontSize: 11,
          color: '#ffffff',
        },
        labelLayout: { hideOverlap: true },
        labelLine: { show: false },
        itemStyle: { borderWidth: 1, borderColor: '#fff' },
        emphasis: { scale: true, scaleSize: 4 },
        data: pie.map((item) => ({
          name: item.name,
          value: item.value,
          itemStyle: { color: item.color },
          code: item.code,
          // 供 tooltip 之外的调用方核对总量
          share: total > 0 ? Number(((item.value / total) * 100).toFixed(1)) : 0,
        })),
      },
    ],
  }
}

/**
 * 构建 ECharts 柱状图 option（三区设施总数）。
 *
 * 版面约束同上：`containLabel: true` 必须开，否则 y 轴刻度（"2476" 这种四位数）
 * 会被默认 10% 的 grid.left 切掉左边一两位——截图里那串 ",00" 就是这个原因。
 *
 * @param {Array<{code: string, name: string, value: number}>} bar
 * @returns {object} ECharts option
 */
export function buildBarOption(bar) {
  return {
    height: CHART_HEIGHT_PX,
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' }, confine: true },
    grid: { left: 6, right: 12, top: 18, bottom: 4, containLabel: true },
    xAxis: {
      type: 'category',
      data: bar.map((item) => item.name),
      axisTick: { show: false },
      axisLabel: { fontSize: 11, interval: 0, color: '#374151' },
    },
    yAxis: {
      type: 'value',
      axisLabel: { fontSize: 11, color: '#6b7280' },
      splitLine: { lineStyle: { type: 'dashed', color: '#e5e7eb' } },
    },
    series: [
      {
        type: 'bar',
        barMaxWidth: 34,
        itemStyle: { borderRadius: [3, 3, 0, 0] },
        label: { show: true, position: 'top', fontSize: 11, color: '#374151' },
        data: bar.map((item) => ({ value: item.value, code: item.code })),
      },
    ],
  }
}

/**
 * 饼图点击联动（FR-M3-05 规则 2 / AC-M3-05-1）：
 * 选中类别高亮，其余类别图层透明度降至 DIMMED_OPACITY；再次点击同类别恢复全部。
 * 图层树状态经 layer:visibilitychange 广播同步（AR-18）。
 * @param {string} code 点击的大类编码（再次点击同 code 取消高亮）
 * @returns {{highlighted: string | null}} 本次高亮结果
 */
export function highlightCategory(code) {
  const map = getMap()
  if (!map) {
    throw new Error('地图尚未初始化，无法联动高亮')
  }
  const { highlightLayerOpacity } = getLinkedLayers()
  const isToggleOff = highlightCategory.current === code
  const next = isToggleOff ? null : code
  for (const [layerCode, layer] of highlightLayerOpacity) {
    const isTarget = layerCode === next
    const opacity = next === null || isTarget ? 1 : DIMMED_OPACITY
    // 设施图层是 GeoJSON（FeatureGroup），没有 setOpacity，交给 core 的能力降级链（D-1）
    applyLayerOpacity(layer, opacity)
    eventBus.emit(EVENTS.LAYER_VISIBILITYCHANGE, { layerId: layerCode, visible: opacity > 0 })
  }
  highlightCategory.current = next
  return { highlighted: next }
}

/** 点击高亮的当前选中态（模块级） */
highlightCategory.current = null

/**
 * 柱状图点击联动（FR-M3-05 规则 3）：地图定位到对应行政区并广播选中。
 * @param {string} districtCode 行政区代码
 * @param {{lon: number, lat: number, zoom?: number}} center 该区概略中心（由调用方从字典/边界提供）
 * @returns {void}
 */
export function locateDistrict(districtCode, center) {
  const map = getMap()
  if (!map) {
    throw new Error('地图尚未初始化，无法定位行政区')
  }
  if (!center || !Number.isFinite(center.lon) || !Number.isFinite(center.lat)) {
    throw new Error('定位需要该区的中心坐标')
  }
  map.flyTo([center.lat, center.lon], center.zoom || 11)
  eventBus.emit(EVENTS.FEATURE_SELECT, { districtCode })
}

/**
 * 取参与联动的五类设施图层（layerRegistry 按 'facility-<大类编码小写>' 登记，
 * 与 R3 图层树/mapStore 的 FACILITY_LAYER_IDS 约定一致）。
 * 图层登记后联动即生效；未登记的类别跳过。
 * @returns {{highlightLayerOpacity: Array<[string, object]>}}
 */
function getLinkedLayers() {
  const layers = []
  for (const code of CATEGORY_ORDER) {
    const layer = getLayer(`facility-${code.toLowerCase()}`)
    if (layer) {
      layers.push([code, layer])
    }
  }
  return { highlightLayerOpacity: layers }
}
