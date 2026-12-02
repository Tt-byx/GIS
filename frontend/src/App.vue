<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import {
  ensureMap,
  zoomIn,
  zoomOut,
  resetView,
  prevView,
  measure,
  clearMeasure,
  toggleFullscreen,
  screenshot,
  toggleLayer,
  changeOpacity,
  applyLayerState,
} from '@/modules/map-base'
import { getMap } from '@/core/mapInstance'
import LayerTree from '@/components/LayerTree.vue'
import MapLegend from '@/components/MapLegend.vue'
import PanelShell from '@/components/PanelShell.vue'
import ChartPanel from '@/components/ChartPanel.vue'
import { searchByAttr, flyToFeature, suggest, queryByClick, queryByGeometry, searchNearby, clearGeometry, highlightFacilities, EMPTY_RESULT_TEXT, EMPTY_NEARBY_TEXT } from '@/modules/query'
import { loadFacilityLayers, getCachedFacilities } from '@/modules/query'
import { assemblePanelRows } from '@/modules/query/detailPanel'
import { useFilterStore } from '@/stores/filterStore'
import { useMapStore } from '@/stores/mapStore'
import { applyHeatmap, clearHeatmap, applyCluster, clearCluster, applyClassBreaks, clearClassBreaks, loadChartData, buildPieOption, buildBarOption, highlightCategory, locateDistrict, enterCompare, exitCompare } from '@/modules/theme-viz'
import { runBuffer } from '@/modules/analysis/buffer'
import { runServiceArea, renderServiceAreaLayer } from '@/modules/analysis/serviceArea'
import { runAccessibility, renderAccessibilityLayer } from '@/modules/analysis/accessibility'
import { clearAllAnalysisResults, addAnalysisResult } from '@/modules/analysis/resultManage'
import { runExport } from '@/modules/report/export'
import { fetchDict } from '@/api/meta'
import { fetchDistrictStats } from '@/api/stats'
import { eventBus, EVENTS } from '@/core/eventBus'

const filterStore = useFilterStore()
const mapStore = useMapStore()

// 当前左侧激活 Tab
const activeTab = ref('layers') // 'layers' | 'query' | 'analysis' | 'report'

// 字典（API-01，会话内一次；下拉数据源）
const dict = ref({ categories: [], districts: [], streets: [] })

// 设施检索状态
const keyword = ref('')
const selectedCategory = ref('')
const selectedCategoryL2 = ref('')
const selectedDistrict = ref('')
const selectedStreet = ref('')
const searchResults = ref([])
const isSearching = ref(false)
const resultTotal = ref(0)
// 最后一次查询类型：attr / rect / nearby / clickSelect（决定空状态文案与列表展示）
const lastQueryType = ref('attr')

// 名称联想（FR-M2-05）
const suggestList = ref([])
const isSuggestOpen = ref(false)

// 空间查询模式（地图点击分发）：null 点选查 / rect 框选 / nearby 周边
const queryMode = ref(null)
const nearbyRadius = ref(1000)
const rectClicks = ref([])

// 专题可视化模式：category / classBreaks / heatmap / cluster（M3，任务 T-045/046/047）
const themeMode = ref('category')
const classLevel = ref('street')
const classMetric = ref('count')
const facilityCounts = ref({})

// 图层对比（FR-M3-06）
const compareLayerA = ref('')
const compareLayerB = ref('')
const compareOpacity = ref(0.5)
const isCompareOn = ref(false)

// 图表数据（T-048，API-04 仅一次请求语义）
const pieOption = ref(null)
const barOption = ref(null)
// 三区概略中心（演示定位用；区边界要素就位后可由后端/边界计算）
const DISTRICT_CENTERS = {
  '420111': { lon: 114.34, lat: 30.5 },
  '420106': { lon: 114.31, lat: 30.55 },
  '420105': { lon: 114.21, lat: 30.55 },
}

// 详情面板状态
const detailVisible = ref(false)
const detailTitle = ref('设施详情')
const detailRows = ref([])

// 空间分析状态
const bufferRadius = ref(1000)
const bufferDissolve = ref(true)
const serviceAreaMode = ref('WALK')
const serviceAreaThreshold = ref(15)
const accessThreshold = ref(15)
const accessDecay = ref('GAUSSIAN')
const analysisMessage = ref('')

// 统计报表状态
const statRows = ref([])
// 统计元信息（metric / unit / dataDate 由 API-04 返回，用于拼表头）
const statMeta = ref({ metric: 'count', unit: '', dataDate: '' })

// 中类候选项（随大类联动，来自 API-01 字典）
const categoryL2Options = computed(() => {
  const cat = dict.value.categories.find((item) => item.l1 === selectedCategory.value)
  return cat ? cat.children : []
})

// 街道候选项（随行政区联动）
const streetOptions = computed(() =>
  selectedDistrict.value
    ? dict.value.streets.filter((street) => street.districtCode === selectedDistrict.value)
    : dict.value.streets,
)

/** 组装面板装配所需的字典翻译表 */
const panelDict = computed(() => {
  const l1NameByCode = {}
  const l2NameByCode = {}
  for (const cat of dict.value.categories) {
    l1NameByCode[cat.l1] = cat.l1Name
    for (const child of cat.children || []) {
      l2NameByCode[child.l2] = child.l2Name
    }
  }
  return { l1NameByCode, l2NameByCode }
})

onMounted(async () => {
  // ensureMap 首次调用会同步返回 null（内部 initMap 是异步的），必须等 map:ready 再取实例，
  // 否则下面 map.on(...) 抛 TypeError 会中断整个 mounted 钩子，导致字典/图表/设施层全部不加载
  let map = ensureMap('map')
  if (!map) {
    map = await new Promise((resolve) => {
      const timer = setTimeout(() => resolve(getMap()), 10000)
      eventBus.on(EVENTS.MAP_READY, () => {
        clearTimeout(timer)
        resolve(getMap())
      })
    })
  }
  if (!map) {
    console.error('地图初始化超时，跳过依赖地图的初始化步骤')
    return
  }

  // 监听要素选中事件，打开右侧属性面板（载荷为完整设施对象）
  eventBus.on(EVENTS.FEATURE_SELECT, (feature) => {
    if (feature && feature.facCode) {
      openDetailPanel(feature)
    }
  })

  // theme:change → mapStore 图例模式桥接（R3 的 MapLegend 四模式消费 store 状态）
  eventBus.on(EVENTS.THEME_CHANGE, ({ mode, params }) => {
    if (mode === 'category') {
      mapStore.setLegendMode('category')
    } else if (mode === 'classBreaks') {
      mapStore.setLegendMode('class', (params.legendItems || []).map((item) => item.rangeText))
    } else if (mode === 'heatmap') {
      mapStore.setLegendMode('heat')
    } else if (mode === 'cluster') {
      mapStore.setLegendMode('cluster')
    }
  })

  // 地图点击分发：点选查 / 框选取角点 / 周边取中心
  map.on('click', handleMapClick)

  // 字典（API-01）：下拉数据源；失败静默降级为静态大类选项
  try {
    dict.value = await fetchDict()
  } catch (err) {
    console.warn('字典加载失败，下拉退化为静态大类', err)
  }

  // 图表数据（T-048）：会话内仅请求一次
  try {
    const chartData = await loadChartData()
    pieOption.value = buildPieOption(chartData.pie)
    barOption.value = buildBarOption(chartData.bar)
  } catch (err) {
    console.error('统计数据加载失败:', err)
  }
  // 设施点数据层（R4 集成件）：全量拉取 + 五类分类符号图层 + 登记 facility-*
  try {
    const { counts } = await loadFacilityLayers()
    facilityCounts.value = counts
    applyLayerState()
    ElMessage.success(`设施点加载完成：${Object.values(counts).reduce((sum, n) => sum + n, 0)} 条`)
  } catch (err) {
    console.error('设施点图层加载失败:', err)
    ElMessage.error('设施图层加载失败，请检查地图服务')
  }

})

/** 打开属性面板（15 字段，字典译名） */
function openDetailPanel(feature) {
  detailTitle.value = feature.name || '设施详情'
  detailRows.value = assemblePanelRows(feature, panelDict.value)
  detailVisible.value = true
}

// 图层控制处理
function handleLayerToggle({ layerId, visible }) {
  toggleLayer(layerId, visible)
}

function handleOpacityChange({ layerId, opacity }) {
  changeOpacity(layerId, opacity)
}

// 设施检索处理（FR-M2-01：条件写入 filterStore，由模块统一组装）
async function handleSearch({ locate = true, resetPage = true } = {}) {
  // 翻页时不能再走 setFilter：它在任一条件存在时会把 page 重置为 1，导致永远停在第 1 页
  if (resetPage) {
    filterStore.setFilter({
      keyword: keyword.value,
      categoryL1: selectedCategory.value,
      categoryL2: selectedCategoryL2.value,
      districtCode: selectedDistrict.value,
      streetCode: selectedStreet.value,
    })
  }
  isSearching.value = true
  lastQueryType.value = 'attr'
  try {
    const res = await searchByAttr()
    searchResults.value = res.list || []
    resultTotal.value = res.total
    // 命中后在地图上高亮本页结果，否则 5000+ 点里分不清哪几个是查到的
    const hl = highlightFacilities(searchResults.value)
    if (hl.count > 0 && resultTotal.value > hl.count) {
      ElMessage.success(`本页 ${hl.count} 条已在地图上标出，共 ${resultTotal.value} 条`)
    }
    // 命中后把视野对准结果：多个结果缩放到全部可见，单个结果 flyTo 定位
    if (locate && hl.count > 0) {
      const activeMap = getMap()
      if (hl.count > 1 && activeMap && hl.bounds && hl.bounds.isValid()) {
        activeMap.fitBounds(hl.bounds, { padding: [48, 48], maxZoom: 15 })
      } else {
        flyToFeature(searchResults.value[0])
      }
    }
    return res
  } catch (err) {
    console.error('检索失败:', err)
    ElMessage.error('检索失败，请稍后重试')
    return null
  } finally {
    isSearching.value = false
  }
}

// 分页（FR-M2-01：page>=1，稳定排序）
function handlePageChange(delta) {
  const target = filterStore.page + delta
  if (target < 1 || (resultTotal.value && target * filterStore.size > resultTotal.value)) {
    return
  }
  filterStore.setPage(target)
  // 翻页：不重置页码、不重新定位
  handleSearch({ locate: false, resetPage: false })
}

// 名称联想（FR-M2-05：300ms 防抖在模块内，失败静默）
// 高德联想返回的是武汉市全域，点进外区候选会飞到研究区外（那里没有底图瓦片），
// 因此只保留三个研究区内的候选；外区设施用「查询设施」按钮仍可查到并定位。
async function handleSuggestInput() {
  const { list } = await suggest(keyword.value)
  const inArea = new Set((dict.value.districts || []).map((d) => d.name))
  const filtered = inArea.size > 0 ? list.filter((item) => inArea.has(item.district)) : list
  suggestList.value = filtered
  isSuggestOpen.value = filtered.length > 0
}

// 选中联想候选：先把输入框回填为选中名称（否则仍拿手打的关键字去查，必然查不到），
// 再用该名称检索一次让右侧列表/高亮同步；候选不在设施库时仅按坐标定位（FR-M2-05 规则 4）
async function handleSelectSuggest(item) {
  isSuggestOpen.value = false
  suggestList.value = []
  keyword.value = item.name // 回填：搜索框必须显示点中的那一条
  flyToFeature({ lon: item.lon, lat: item.lat })
  const res = await handleSearch({ locate: false })
  if (!res) {
    return
  }
  if (res.total === 0) {
    ElMessage.info(`「${item.name}」不在研究区设施库内，已按其坐标定位`)
    return
  }
  if (res.list.length === 1) {
    // 库里正好一条：以库内坐标为准（高德坐标与本库可能有几十米偏差），并直接打开详情
    flyToFeature(res.list[0])
    openDetailPanel(res.list[0])
  }
}

// 检索结果列表点击
function handleSelectFeature(item) {
  flyToFeature(item)
  openDetailPanel(item)
}

// 地图点击分发（FR-M2-02/03/04）
async function handleMapClick(event) {
  const lon = event.latlng.lng
  const lat = event.latlng.lat
  try {
    if (queryMode.value === 'rect') {
      // 框选：两次点击取左上/右下构造矩形（相交查询，FR-M2-03）
      rectClicks.value.push([lon, lat])
      if (rectClicks.value.length < 2) {
        ElMessage.info('已记录第一个角点，请点击对角')
        return
      }
      const [[lonA, latA], [lonB, latB]] = rectClicks.value
      const west = Math.min(lonA, lonB)
      const east = Math.max(lonA, lonB)
      const south = Math.min(latA, latB)
      const north = Math.max(latA, latB)
      queryMode.value = null
      lastQueryType.value = 'rect'
      const res = await queryByGeometry({
        shape: 'rect',
        geometry: {
          type: 'Polygon',
          coordinates: [[[west, north], [east, north], [east, south], [west, south], [west, north]]],
        },
      })
      fillQueryResults(res)
    } else if (queryMode.value === 'nearby') {
      // 周边：点击取中心，半径 1km 默认（FR-M2-04）
      queryMode.value = null
      lastQueryType.value = 'nearby'
      const res = await searchNearby({
        lon,
        lat,
        radius: Number(nearbyRadius.value),
        categoryL1: selectedCategory.value || 'ALL',
      })
      fillQueryResults(res)
    } else {
      // 点选查询（FR-M2-02）：0 静默；1 直开面板；≥2 列表选择
      const res = await queryByClick({ lon, lat })
      if (res.total >= 2) {
        lastQueryType.value = 'clickSelect'
        searchResults.value = res.list
        resultTotal.value = res.total
        activeTab.value = 'query'
        ElMessage.info(`该位置有 ${res.total} 个设施，请在列表中选择`)
      }
    }
  } catch (err) {
    console.error('空间查询失败:', err)
    ElMessage.error('查询失败：' + (err.message || '请稍后重试'))
  }
}

/** 填充空间查询结果列表 */
function fillQueryResults(res) {
  searchResults.value = res.list
  resultTotal.value = res.total
  activeTab.value = 'query'
}

/** 清除空间查询绘制与结果（FR-M2-03 规则 4） */
function handleClearQueryGeometry() {
  queryMode.value = null
  rectClicks.value = []
  clearGeometry()
}

// 专题模式切换（FR-M3-01/02/03/04）
function handleThemeChange(mode) {
  themeMode.value = mode
  try {
    if (mode === 'category') {
      clearHeatmap()
      clearCluster()
      clearClassBreaks()
      eventBus.emit(EVENTS.THEME_CHANGE, { mode: 'category', params: {} })
    } else if (mode === 'classBreaks') {
      clearHeatmap()
      clearCluster()
      const facilities = getCachedFacilities() || []
      // 分级设色由模块拉取 API-04 与边界要素；区间文本经 THEME_CHANGE 写入图例
      applyClassBreaks({ level: classLevel.value, metric: classMetric.value })
      if (facilities.length === 0) {
        console.warn('设施点未加载，分级设色的统计面已渲染但点层数据缺失')
      }
    } else if (mode === 'heatmap') {
      clearCluster()
      clearClassBreaks()
      const facilities = getCachedFacilities() || []
      applyHeatmap(facilities, { categoryL1: selectedCategory.value || 'ALL' })
    } else if (mode === 'cluster') {
      clearHeatmap()
      clearClassBreaks()
      const facilities = getCachedFacilities() || []
      applyCluster(facilities)
    }
  } catch (err) {
    console.error('专题模式切换失败:', err)
    ElMessage.error('专题切换失败：' + (err.message || '请稍后重试'))
  }
}

// 图层对比（FR-M3-06）
function handleEnterCompare() {
  const layerIds = [compareLayerA.value, compareLayerB.value].filter(Boolean)
  enterCompareSafe(layerIds)
  isCompareOn.value = true
}

function enterCompareSafe(layerIds) {
  // theme-viz 已在文件头静态引入：原先是 import() 懒加载，与静态引入同模块混用，
  // 构建期报「dynamic import will not move module into another chunk」，且快速点退出会拿到未就绪的 Promise。
  try {
    enterCompare({ layerIds, opacity: Number(compareOpacity.value) })
    ElMessage.success('已进入图层对比，退出时恢复原状态')
  } catch (err) {
    console.error('进入图层对比失败:', err)
    ElMessage.error('进入对比失败：' + (err.message || '至少需要 2 个图层'))
    isCompareOn.value = false
  }
}

function handleExitCompare() {
  exitCompare()
  isCompareOn.value = false
  ElMessage.success('已退出图层对比')
}

// 图表点击联动（FR-M3-05）
function handleChartClick(params) {
  try {
    if (params.seriesType === 'pie' && params.data && params.data.code) {
      highlightCategory(params.data.code)
    } else if (params.seriesType === 'bar' && params.data && params.data.code) {
      const center = DISTRICT_CENTERS[params.data.code]
      locateDistrict(params.data.code, center)
    }
  } catch (err) {
    console.error('图表联动失败:', err)
    ElMessage.error('联动失败：' + (err.message || '地图尚未就绪'))
  }
}

// 空间分析运行（R5 的 T-049/050/051，保持原有装配）
function handleRunBuffer() {
  analysisMessage.value = '正在计算缓冲区...'
  try {
    const pts = searchResults.value.length > 0
      ? searchResults.value
      : [{ lon: 114.30, lat: 30.50 }, { lon: 114.32, lat: 30.52 }]
    const result = runBuffer({
      points: pts,
      radius: Number(bufferRadius.value),
      dissolve: bufferDissolve.value,
    })
    addAnalysisResult({
      id: `buffer-${Date.now()}`,
      type: 'buffer',
      name: `缓冲区 (${bufferRadius.value}m)`,
      geojson: result.featureCollection,
      stats: result.stats,
    })
    analysisMessage.value = `缓冲区计算完成：覆盖居民点 ${result.stats.coveredResidentialCount} 个，覆盖率 ${(result.stats.coverageRate * 100).toFixed(1)}%`
  } catch (e) {
    analysisMessage.value = `缓冲区分析失败: ${e.message}`
  }
}

// 服务区分析运行
async function handleRunServiceArea() {
  analysisMessage.value = '正在请求网络服务区...'
  try {
    const res = await runServiceArea({
      categoryL2: 'CHC',
      travelMode: serviceAreaMode.value,
      thresholds: [Number(serviceAreaThreshold.value)],
    })
    renderServiceAreaLayer(res)
    addAnalysisResult({
      id: `sa-${Date.now()}`,
      type: 'serviceArea',
      name: `服务区 (${serviceAreaThreshold.value}min)`,
      geojson: {
        type: 'FeatureCollection',
        features: res.areas.map((a) => a.feature).filter(Boolean),
      },
    })
    analysisMessage.value = `服务区生成成功：总小区 ${res.summary.totalCommunity}，未覆盖 ${res.summary.uncoveredCount}`
  } catch (e) {
    analysisMessage.value = `服务区请求失败: ${e.message}`
  }
}

// 2SFCA 可达性运行
async function handleRunAccessibility() {
  analysisMessage.value = '正在执行 2SFCA 可达性分析...'
  try {
    const res = await runAccessibility({
      thresholdMinutes: Number(accessThreshold.value),
      decay: accessDecay.value,
    })
    if (!res.success) {
      analysisMessage.value = res.message
      return
    }
    renderAccessibilityLayer(res)
    addAnalysisResult({
      id: `access-${Date.now()}`,
      type: 'accessibility',
      name: `可达性 (${accessThreshold.value}min)`,
      geojson: res.featureCollection,
      stats: res.stats,
    })
    analysisMessage.value = `可达性计算完成：最高分 ${res.stats.max}，平均分 ${res.stats.mean}`
  } catch (e) {
    analysisMessage.value = `可达性计算失败: ${e.message}`
  }
}

// 一键清除分析结果
function handleClearAnalysis() {
  clearAllAnalysisResults()
  analysisMessage.value = '已清除全部分析图层'
}

// 统计报表取数（API-04）：params 与查询同名同值，导出/展示共用
async function loadDistrictStats() {
  const res = await fetchDistrictStats({
    level: classLevel.value,
    categoryL1: selectedCategory.value || 'ALL',
    metric: classMetric.value,
    districtCode: selectedDistrict.value || undefined,
  })
  const meta = {
    metric: res.metric || classMetric.value,
    unit: res.unit || '',
    dataDate: res.dataDate || '',
  }
  statMeta.value = meta
  // unit / dataDate 是接口级的常量，逐行补上以便前端直出 CSV 时成列
  statRows.value = (res.list || []).map((row) => ({
    ...row,
    unit: meta.unit,
    dataDate: meta.dataDate,
  }))
  return statRows.value
}

// 表头与后端 ExportService.statHeaders() 保持一致（7 列，metric=count 时少一列「设施数」）
function buildStatHeaders(metric) {
  const metricLabel =
    metric === 'density' ? '设施密度(个/km²)' : metric === 'perCapita' ? '每万人设施数' : '设施数'
  const headers = [
    { key: 'unitCode', label: '单元代码' },
    { key: 'unitName', label: '单元名称' },
    { key: 'value', label: metricLabel },
    { key: 'unit', label: '单位' },
  ]
  if (metric !== 'count') headers.push({ key: 'facCount', label: '设施数' })
  headers.push({ key: 'popTotal', label: '常住人口' }, { key: 'dataDate', label: '数据版本' })
  return headers
}

// 导出处理
async function handleExportReport(format) {
  try {
    await loadDistrictStats()
  } catch (err) {
    // 取数失败不阻塞导出：rows 为空时前端直出「只有表头」的文件
    console.warn('统计取数失败，导出将使用当前已有数据', err)
  }
  const headers = buildStatHeaders(statMeta.value.metric)
  await runExport({
    type: 'STAT_DISTRICT',
    format,
    headers,
    // 空表时不再塞兜底数据，交给 runExport 输出「只有表头」的文件
    rows: statRows.value,
    // 与 API-04 查询参数同名同值，保证导出跟随界面当前筛选
    params: {
      level: classLevel.value,
      categoryL1: selectedCategory.value || 'ALL',
      metric: classMetric.value,
      districtCode: selectedDistrict.value || null,
    },
    filename: 'stat_report',
  })
}
</script>

<template>
  <div class="app-layout">
    <!-- 顶栏与地图工具条 -->
    <header class="app-topbar">
      <div class="brand-title">武汉市三区五类公共服务设施 WebGIS 平台</div>
      <div class="map-toolbar">
        <button type="button" class="btn" title="放大" @click="zoomIn">放大 +</button>
        <button type="button" class="btn" title="缩小" @click="zoomOut">缩小 -</button>
        <button type="button" class="btn" title="复位视角" @click="resetView">复位</button>
        <button type="button" class="btn" title="上一视图" @click="prevView">返回</button>
        <button type="button" class="btn" title="距离量算" @click="measure({ mode: 'distance' })">测距</button>
        <button type="button" class="btn" title="面积量算" @click="measure({ mode: 'area' })">测面</button>
        <button type="button" class="btn btn-warning" title="清除量算" @click="clearMeasure">清测</button>
        <button type="button" class="btn" title="全屏切换" @click="toggleFullscreen">全屏</button>
        <button type="button" class="btn btn-primary" title="导出地图截图" @click="screenshot">截图</button>
      </div>
    </header>

    <div class="app-body">
      <!-- 左侧多功能面板 -->
      <aside class="app-left-panel">
        <nav class="nav-tabs">
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'layers' }"
            @click="activeTab = 'layers'"
          >
            图层
          </button>
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'query' }"
            @click="activeTab = 'query'"
          >
            检索
          </button>
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'analysis' }"
            @click="activeTab = 'analysis'"
          >
            分析
          </button>
          <button
            type="button"
            class="tab-btn"
            :class="{ active: activeTab === 'report' }"
            @click="activeTab = 'report'"
          >
            报表
          </button>
        </nav>

        <div class="tab-content">
          <!-- 图层与图例面板 + 专题可视化（M3：FR-M3-01/02/03/04/06） -->
          <div v-show="activeTab === 'layers'" class="tab-pane">
            <LayerTree
              @layer-toggle="handleLayerToggle"
              @opacity-change="handleOpacityChange"
            />
            <hr class="divider" />

            <h4 class="section-title">专题可视化</h4>
            <div class="theme-actions">
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': themeMode === 'category' }"
                @click="handleThemeChange('category')"
              >
                分类符号
              </button>
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': themeMode === 'classBreaks' }"
                @click="handleThemeChange('classBreaks')"
              >
                分级设色
              </button>
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': themeMode === 'heatmap' }"
                @click="handleThemeChange('heatmap')"
              >
                热力图
              </button>
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': themeMode === 'cluster' }"
                @click="handleThemeChange('cluster')"
              >
                聚合图
              </button>
            </div>

            <!-- 分级设色参数（FR-M3-02 输入：层级/指标） -->
            <div v-if="themeMode === 'classBreaks'" class="form-row">
              <label>层级:</label>
              <select v-model="classLevel" class="select-field small" @change="handleThemeChange('classBreaks')">
                <option value="street">街道级</option>
                <option value="district">区级</option>
              </select>
              <label>指标:</label>
              <select v-model="classMetric" class="select-field small" @change="handleThemeChange('classBreaks')">
                <option value="count">设施数</option>
                <option value="density">密度</option>
                <option value="perCapita">每万人</option>
              </select>
            </div>

            <!-- 图层叠加对比（FR-M3-06：2–3 层，退出恢复快照） -->
            <h4 class="section-title">图层叠加对比</h4>
            <div class="form-row">
              <select v-model="compareLayerA" class="select-field small">
                <option value="">选择图层 A</option>
                <option v-for="id in mapStore.layersByGroup('facility')" :key="id.id" :value="id.id">{{ id.name }}</option>
              </select>
              <select v-model="compareLayerB" class="select-field small">
                <option value="">选择图层 B</option>
                <option v-for="id in mapStore.layersByGroup('facility')" :key="id.id" :value="id.id">{{ id.name }}</option>
              </select>
            </div>
            <div class="form-row">
              <label>透明度:</label>
              <input v-model.number="compareOpacity" type="range" min="0.1" max="0.9" step="0.1" class="opacity-slider" />
              <span class="opacity-value">{{ compareOpacity.toFixed(1) }}</span>
            </div>
            <button v-if="!isCompareOn" type="button" class="btn btn-primary btn-block" :disabled="!compareLayerA || !compareLayerB" @click="handleEnterCompare">
              进入对比
            </button>
            <button v-else type="button" class="btn btn-warning btn-block" @click="handleExitCompare">
              退出对比（恢复原状态）
            </button>

            <hr class="divider" />
            <h4 class="section-title">五类设施分布</h4>
            <div v-for="code in Object.keys(facilityCounts)" :key="code" class="facility-count-row">
              {{ code }}：{{ facilityCounts[code] }} 条
            </div>
            <hr class="divider" />
            <MapLegend />
          </div>

          <!-- 设施检索面板（FR-M2-01 组合筛选 / FR-M2-05 联想 / FR-M2-03 框选 / FR-M2-04 周边） -->
          <div v-show="activeTab === 'query'" class="tab-pane">
            <div class="query-form">
              <div class="suggest-box">
                <input
                  v-model="keyword"
                  type="text"
                  placeholder="搜索设施名称（输入 2 字联想）..."
                  class="input-field"
                  @input="handleSuggestInput"
                  @keyup.enter="handleSearch()"
                />
                <ul v-if="isSuggestOpen" class="suggest-list">
                  <li
                    v-for="item in suggestList"
                    :key="item.name"
                    class="suggest-item"
                    @click="handleSelectSuggest(item)"
                  >
                    {{ item.name }}（{{ item.district }}）
                  </li>
                </ul>
              </div>
              <select v-model="selectedCategory" class="select-field" @change="selectedCategoryL2 = ''">
                <option value="">全部大类</option>
                <option v-for="cat in dict.categories" :key="cat.l1" :value="cat.l1">{{ cat.l1Name }}</option>
              </select>
              <select v-model="selectedCategoryL2" class="select-field" :disabled="!selectedCategory">
                <option value="">全部中类</option>
                <option v-for="child in categoryL2Options" :key="child.l2" :value="child.l2">{{ child.l2Name }}</option>
              </select>
              <select v-model="selectedDistrict" class="select-field" @change="selectedStreet = ''">
                <option value="">全部行政区</option>
                <option v-for="dist in dict.districts" :key="dist.code" :value="dist.code">{{ dist.name }}</option>
              </select>
              <select v-model="selectedStreet" class="select-field" :disabled="!selectedDistrict">
                <option value="">全部街道</option>
                <option v-for="street in streetOptions" :key="street.code" :value="street.code">{{ street.name }}</option>
              </select>
              <button
                type="button"
                class="btn btn-primary btn-block"
                :disabled="isSearching"
                @click="handleSearch()"
              >
                {{ isSearching ? '正在查询...' : '查询设施' }}
              </button>
            </div>

            <div class="spatial-actions">
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': queryMode === 'rect' }"
                @click="queryMode = 'rect'; rectClicks = []; ElMessage.info('框选模式：依次点击矩形两个对角')"
              >
                框选查询
              </button>
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': queryMode === 'nearby' }"
                @click="queryMode = 'nearby'; ElMessage.info('周边模式：点击地图取中心')"
              >
                查附近
              </button>
              <select v-model.number="nearbyRadius" class="select-field small" :disabled="queryMode !== 'nearby'">
                <option :value="1000">1 km</option>
                <option :value="2000">2 km</option>
                <option :value="5000">5 km</option>
              </select>
              <button type="button" class="btn btn-warning" @click="handleClearQueryGeometry">清除框选</button>
            </div>

            <div class="result-list">
              <div v-if="searchResults.length === 0" class="empty-hint">
                {{ lastQueryType === 'nearby' ? EMPTY_NEARBY_TEXT : EMPTY_RESULT_TEXT }}
              </div>
              <div
                v-for="item in searchResults"
                :key="item.facCode || item.name"
                class="result-item"
                @click="handleSelectFeature(item)"
              >
                <div class="item-name">
                  {{ item.name }}
                  <span v-if="typeof item.distanceM === 'number'" class="item-distance">{{ item.distanceM }}m</span>
                </div>
                <div class="item-meta">{{ item.address || item.districtName || '武汉市' }}</div>
              </div>
            </div>

            <!-- 分页（FR-M2-01：稳定分页） -->
            <div v-if="lastQueryType === 'attr' && resultTotal > 0" class="pager">
              <button type="button" class="btn" :disabled="filterStore.page <= 1" @click="handlePageChange(-1)">上一页</button>
              <span class="pager-info">第 {{ filterStore.page }} 页 / 共 {{ Math.max(1, Math.ceil(resultTotal / filterStore.size)) }} 页（{{ resultTotal }} 条）</span>
              <button
                type="button"
                class="btn"
                :disabled="filterStore.page * filterStore.size >= resultTotal"
                @click="handlePageChange(1)"
              >
                下一页
              </button>
            </div>
          </div>

          <!-- 空间分析面板 -->
          <div v-show="activeTab === 'analysis'" class="tab-pane">
            <section class="analysis-section">
              <h4>M4 缓冲区分析</h4>
              <div class="form-row">
                <label>半径(米):</label>
                <input v-model.number="bufferRadius" type="number" min="100" max="5000" step="100" class="input-field small" />
              </div>
              <div class="form-row">
                <label>
                  <input v-model="bufferDissolve" type="checkbox" /> 融合重叠面 (dissolve)
                </label>
              </div>
              <button type="button" class="btn btn-primary btn-block" @click="handleRunBuffer">执行缓冲区分析</button>
            </section>

            <section class="analysis-section">
              <h4>M4 网络服务区分析</h4>
              <div class="form-row">
                <label>出行方式:</label>
                <select v-model="serviceAreaMode" class="select-field small">
                  <option value="WALK">步行</option>
                  <option value="DRIVE">车行</option>
                </select>
              </div>
              <div class="form-row">
                <label>阈值(分钟):</label>
                <select v-model.number="serviceAreaThreshold" class="select-field small">
                  <option :value="5">5 分钟</option>
                  <option :value="10">10 分钟</option>
                  <option :value="15">15 分钟</option>
                </select>
              </div>
              <button type="button" class="btn btn-primary btn-block" @click="handleRunServiceArea">生成网络服务区</button>
            </section>

            <section class="analysis-section">
              <h4>M4 2SFCA 可达性分析</h4>
              <div class="form-row">
                <label>阈值(分钟):</label>
                <select v-model.number="accessThreshold" class="select-field small">
                  <option :value="5">5 分钟</option>
                  <option :value="10">10 分钟</option>
                  <option :value="15">15 分钟</option>
                </select>
              </div>
              <div class="form-row">
                <label>衰减类型:</label>
                <select v-model="accessDecay" class="select-field small">
                  <option value="GAUSSIAN">高斯衰减</option>
                  <option value="LINEAR">线性衰减</option>
                  <option value="BINARY">两分制</option>
                </select>
              </div>
              <button type="button" class="btn btn-primary btn-block" @click="handleRunAccessibility">计算可达性</button>
            </section>

            <div class="analysis-actions">
              <button type="button" class="btn btn-danger btn-block" @click="handleClearAnalysis">一键清除全部成果</button>
              <div v-if="analysisMessage" class="status-msg">{{ analysisMessage }}</div>
            </div>
          </div>

          <!-- 报表导出面板 -->
          <div v-show="activeTab === 'report'" class="tab-pane">
            <h4>M5 统计报表与成果导出</h4>
            <div class="export-box">
              <button type="button" class="btn btn-primary" @click="handleExportReport('csv')">导出 CSV (含 BOM)</button>
              <button type="button" class="btn btn-primary" @click="handleExportReport('xlsx')">导出 Excel (.xlsx)</button>
            </div>
          </div>
        </div>
      </aside>

      <!-- 地图主视区 -->
      <main class="app-map-container">
        <div id="map" class="map-viewer"></div>
      </main>

      <!-- 右侧统计图表区（FR-M3-05：饼图/柱状 + 点击联动，容器高度固定 220px） -->
      <aside class="app-chart-panel">
        <ChartPanel
          v-if="pieOption"
          title="五类设施占比"
          :option="pieOption"
          @chart-click="handleChartClick"
        />
        <ChartPanel
          v-if="barOption"
          title="三区设施总数"
          :option="barOption"
          @chart-click="handleChartClick"
        />
        <div v-if="!pieOption && !barOption" class="empty-hint">统计数据加载中…</div>
      </aside>

      <!-- 属性面板 (固定 15 项字段) -->
      <PanelShell
        :visible="detailVisible"
        :title="detailTitle"
        :rows="detailRows"
        @close="detailVisible = false"
      />
    </div>

    <!-- 底部状态栏 -->
    <footer class="app-bottombar">
      <span>坐标系统：CGCS2000 (EPSG:4490)</span>
      <span>平台状态：就绪 | 接口契约：SPEC-03 FROZEN</span>
      <span>当前数据版本：武汉三区 5 类 25 种公共服务设施</span>
    </footer>
  </div>
</template>

<style scoped>
.app-layout {
  display: flex;
  flex-direction: column;
  height: 100vh;
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
}
.app-topbar {
  height: 50px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 16px;
  background: #1e293b;
  color: #f8fafc;
  border-bottom: 1px solid #334155;
  z-index: 1000;
}
.brand-title {
  font-weight: 600;
  font-size: 16px;
}
.map-toolbar {
  display: flex;
  gap: 6px;
}
.btn {
  padding: 4px 10px;
  font-size: 12px;
  border: 1px solid #475569;
  border-radius: 4px;
  background: #334155;
  color: #f8fafc;
  cursor: pointer;
}
.btn:disabled,
.btn:disabled:hover {
  opacity: 0.45;
  cursor: not-allowed;
  background: #334155;
  border-color: #475569;
}
.btn:hover {
  background: #475569;
}
.btn-primary {
  background: #2563eb;
  border-color: #1d4ed8;
}
.btn-primary:hover {
  background: #1d4ed8;
}
.btn-warning {
  background: #d97706;
  border-color: #b45309;
}
.btn-danger {
  background: #dc2626;
  border-color: #b91c1c;
}
.btn-block {
  width: 100%;
  margin-top: 8px;
}
.app-body {
  display: flex;
  flex: 1;
  min-height: 0;
  position: relative;
}
.app-left-panel {
  width: 320px;
  background: #ffffff;
  border-right: 1px solid #e2e8f0;
  display: flex;
  flex-direction: column;
  z-index: 500;
}
.nav-tabs {
  display: flex;
  border-bottom: 1px solid #e2e8f0;
  background: #f8fafc;
}
.tab-btn {
  flex: 1;
  padding: 10px 0;
  border: none;
  background: transparent;
  font-size: 13px;
  font-weight: 500;
  color: #64748b;
  cursor: pointer;
  border-bottom: 2px solid transparent;
}
.tab-btn.active {
  color: #2563eb;
  border-bottom-color: #2563eb;
  background: #ffffff;
}
.tab-content {
  flex: 1;
  overflow-y: auto;
  padding: 14px;
}
.divider {
  border: 0;
  border-top: 1px solid #e2e8f0;
  margin: 16px 0;
}
.input-field,
.select-field {
  width: 100%;
  padding: 6px 10px;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  font-size: 13px;
  margin-bottom: 8px;
  box-sizing: border-box;
}
.input-field.small,
.select-field.small {
  width: auto;
  margin-bottom: 0;
}
.form-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
  font-size: 13px;
  color: #334155;
}
.analysis-section {
  background: #f8fafc;
  padding: 10px;
  border-radius: 6px;
  margin-bottom: 14px;
  border: 1px solid #f1f5f9;
}
.analysis-section h4 {
  margin: 0 0 8px;
  font-size: 13px;
  color: #1e293b;
}
.status-msg {
  margin-top: 8px;
  font-size: 12px;
  color: #2563eb;
  background: #eff6ff;
  padding: 6px;
  border-radius: 4px;
}
.result-list {
  margin-top: 12px;
}
.result-item {
  padding: 8px;
  border-bottom: 1px solid #f1f5f9;
  cursor: pointer;
}
.result-item:hover {
  background: #f8fafc;
}
.item-name {
  font-size: 13px;
  font-weight: 500;
  color: #0f172a;
}
.item-meta {
  font-size: 11px;
  color: #64748b;
  margin-top: 2px;
}
.empty-hint {
  text-align: center;
  color: #94a3b8;
  font-size: 12px;
  padding: 20px 0;
}
.export-box {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-top: 14px;
}
.app-map-container {
  flex: 1;
  min-width: 0;
  position: relative;
}
.map-viewer {
  width: 100%;
  height: 100%;
}
/* 右侧统计图表区（FR-M3-05） */
.app-chart-panel {
  width: 300px;
  background: #f8fafc;
  border-left: 1px solid #e2e8f0;
  padding: 10px;
  overflow-y: auto;
  z-index: 500;
}
.theme-actions {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
  margin-bottom: 10px;
}
.section-title {
  margin: 0 0 8px;
  font-size: 13px;
  color: #1e293b;
}
.facility-count-row {
  font-size: 12px;
  color: #64748b;
  padding: 2px 0;
}
.spatial-actions {
  display: flex;
  gap: 6px;
  align-items: center;
  margin-top: 10px;
  flex-wrap: wrap;
}
.suggest-box {
  position: relative;
}
.suggest-list {
  position: absolute;
  top: 100%;
  left: 0;
  right: 0;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 4px;
  list-style: none;
  margin: 2px 0 0;
  padding: 0;
  max-height: 180px;
  overflow-y: auto;
  z-index: 600;
  box-shadow: 0 4px 10px rgba(0, 0, 0, 0.08);
}
.suggest-item {
  padding: 6px 10px;
  font-size: 13px;
  color: #0f172a;
  cursor: pointer;
}
.suggest-item:hover {
  background: #eff6ff;
}
.item-distance {
  font-size: 11px;
  color: #2563eb;
  margin-left: 6px;
}
.pager {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 10px;
}
.pager-info {
  font-size: 12px;
  color: #64748b;
}
.opacity-slider {
  flex: 1;
}
.opacity-value {
  width: 32px;
  font-size: 12px;
  color: #334155;
  text-align: right;
}
.app-bottombar {
  height: 32px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 16px;
  background: #0f172a;
  color: #94a3b8;
  font-size: 12px;
  border-top: 1px solid #1e293b;
}
</style>
