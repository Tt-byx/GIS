<script setup>
import { ref, computed, onMounted, watch, nextTick } from 'vue'
import { ElMessage, ElLoading } from 'element-plus'
import {
  ensureMap,
  zoomIn,
  zoomOut,
  resetView,
  prevView,
  measure,
  clearMeasure,
  isMeasuring,
  toggleFullscreen,
  screenshot,
  toggleLayer,
  changeOpacity,
  applyLayerState,
  toggleBasemap,
} from '@/modules/map-base'
import { getMap } from '@/core/mapInstance'
import LayerTree from '@/components/LayerTree.vue'
import MapLegend from '@/components/MapLegend.vue'
import PanelShell from '@/components/PanelShell.vue'
import ChartPanel from '@/components/ChartPanel.vue'
import { searchByAttr, flyToFeature, suggest, queryByClick, queryByGeometry, searchNearby, clearGeometry, highlightFacilities, EMPTY_RESULT_TEXT, EMPTY_NEARBY_TEXT } from '@/modules/query'
import { loadFacilityLayers, getCachedFacilities } from '@/modules/query'
import { loadResidentialLayer } from '@/modules/query/residentialData'
import { assemblePanelRows } from '@/modules/query/detailPanel'
import { useFilterStore } from '@/stores/filterStore'
import { useMapStore } from '@/stores/mapStore'
import { applyHeatmap, clearHeatmap, applyCluster, clearCluster, applyClassBreaks, clearClassBreaks, loadChartData, buildPieOption, buildBarOption, highlightCategory, locateDistrict, enterCompare, exitCompare } from '@/modules/theme-viz'
import { buildOriginBuffer, renderBufferLayer } from '@/modules/analysis/buffer'
import { runServiceArea, renderServiceAreaLayer, isPointInAreas } from '@/modules/analysis/serviceArea'
import { runAccessibility, renderAccessibilityLayer, nearestResult, ACCESS_LEVEL_COLORS } from '@/modules/analysis/accessibility'
import { clearAllAnalysisResults, addAnalysisResult } from '@/modules/analysis/resultManage'
import { runExport } from '@/modules/report/export'
import { fetchDict } from '@/api/meta'
import { fetchDistrictStats } from '@/api/stats'
import { eventBus, EVENTS } from '@/core/eventBus'
import LoginView from '@/views/LoginView.vue'
import { useAuthStore } from '@/stores/authStore'
import { setUnauthorizedHandler } from '@/api/http'

const filterStore = useFilterStore()
const mapStore = useMapStore()
const auth = useAuthStore()

// 令牌失效（1005）时清空登录态并回到登录页；整页刷新可让地图/数据重新按登录态初始化
setUnauthorizedHandler(() => {
  auth.clear()
  window.location.reload()
})

/** 登录成功：等待主布局挂载后直接初始化地图与数据，无需依赖整页刷新 */
async function handleLoginSuccess() {
  await nextTick()
  await initWorkspace()
}

/** 退出登录 */
async function handleLogout() {
  workspaceInitialized = false
  await auth.logout()
  window.location.reload()
}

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
// 联想无匹配时的提示文案（避免"打了字却没下拉"让人以为是页面卡了）
const suggestHint = ref('')
// 上次查询自动回填的四个下拉快照：用户重新输入名称时据此判断能否清空（null = 非自动回填）
const autoFilledFilters = ref(null)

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
// 三区概略中心（演示定位用；02 §5 研究区：青山区 420107 / 武昌区 420106 / 汉阳区 420105）
const DISTRICT_CENTERS = {
  '420107': { lon: 114.39, lat: 30.63, zoom: 13 },
  '420106': { lon: 114.31, lat: 30.55, zoom: 13 },
  '420105': { lon: 114.21, lat: 30.55, zoom: 13 },
}

// 详情面板状态
const detailVisible = ref(false)
const detailTitle = ref('设施详情')
const detailRows = ref([])

// 空间分析状态
const bufferRadius = ref(1000)
const serviceAreaMode = ref('WALK')
const serviceAreaThreshold = ref(15)
const accessThreshold = ref(15)
const accessDecay = ref('GAUSSIAN')
/** 可达性分析范围：空 = 三区全域；选具体区 = 该区（后端按 districtCode 同时筛设施与居住点） */
const analysisDistrict = ref('')
const analysisMessage = ref('')
// 分析对象（FR-M4-01 要 categoryL1、FR-M4-02/04 要 categoryL2，三者都是必填入参）：
// 与「检索」面板条件解耦，谁都不选时不允许执行，禁止拿默认点凑数
const analysisCategory = ref('')
const analysisCategoryL2 = ref('')
// 全量设施缓存（响应式副本，供分析对象按类别取点）
const analysisFacilities = ref([])
// 分析起点：用户在地图上点选的位置（家 / 公司），缓冲区与结论都围绕它
const originPoint = ref(null)
const isPickingOrigin = ref(false)
// 分析范围（服务区用）：地图上框出的矩形，只对该范围内的设施做服务区
const analysisBbox = ref(null) // { w, s, e, n }
const isPickingRange = ref(false)
const rangeClicks = ref([])
/** @type {object | null} 范围矩形图层（Leaflet，非响应式） */
let rangeLayer = null
// 最近设施清单（缓冲区分析后展示）
const analysisDetailList = ref([])
const accessLegendItems = ref([])
const isFullscreen = ref(false)
/** @type {object | null} 起点标记（Leaflet 图层，非响应式） */
let originMarker = null
/** 是否已生成过服务区（决定点击设施是否单独算圈） */
const hasServiceArea = ref(false)
/** @type {object | null} 单个设施的服务区（红色高亮，非响应式） */
let focusAreaLayer = null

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

// 分析对象的中类候选项（随分析大类联动）
const analysisL2Options = computed(() => {
  const cat = dict.value.categories.find((item) => item.l1 === analysisCategory.value)
  return cat ? cat.children : []
})

// 分析对象对应的设施点（来自已加载的全量设施，不再用硬编码兜底点）
const analysisPoints = computed(() => {
  if (!analysisCategory.value) {
    return []
  }
  return analysisFacilities.value.filter(
    (item) =>
      item.categoryL1 === analysisCategory.value &&
      (!analysisCategoryL2.value || item.categoryL2 === analysisCategoryL2.value),
  )
})

// 落在"分析范围"内的设施点（未框选时就是全部）
const analysisPointsInRange = computed(() => {
  const points = analysisPoints.value
  const box = analysisBbox.value
  if (!box) {
    return points
  }
  return points.filter(
    (item) => item.lon >= box.w && item.lon <= box.e && item.lat >= box.s && item.lat <= box.n,
  )
})

// 框内设施的类别汇总：框完就直接告诉用户"这块区域里有哪些设施、各多少个"，点一下即选为分析对象
const rangeFacilityGroups = computed(() => {
  const box = analysisBbox.value
  if (!box) {
    return []
  }
  const groups = new Map()
  for (const item of analysisFacilities.value) {
    if (!(item.lon >= box.w && item.lon <= box.e && item.lat >= box.s && item.lat <= box.n)) {
      continue
    }
    const key = item.categoryL2 || item.categoryL1
    const record = groups.get(key) || { code: key, l1: item.categoryL1, l2: item.categoryL2, count: 0 }
    record.count += 1
    groups.set(key, record)
  }
  const l1Names = {}
  const l2Names = {}
  for (const cat of dict.value.categories) {
    l1Names[cat.l1] = cat.l1Name
    for (const child of cat.children || []) {
      l2Names[child.l2] = child.l2Name
    }
  }
  return [...groups.values()]
    .map((group) => ({
      ...group,
      name: l2Names[group.l2] || l1Names[group.l1] || group.code,
      l1Name: l1Names[group.l1] || group.l1,
    }))
    .sort((a, b) => b.count - a.count)
})

/** 点选框内某类设施：设为分析对象，并把这些点在地图上标出来 */
function pickRangeCategory(group) {
  analysisCategory.value = group.l1
  analysisCategoryL2.value = group.l2 || ''
  highlightFacilities(analysisPointsInRange.value, handlePickFacilityForArea)
}

/**
 * 找出点击位置附近的高亮设施（屏幕距离 14px 内，随缩放自适应）。
 * @param {number} lon
 * @param {number} lat
 * @returns {object | null}
 */
function findFacilityAt(lon, lat) {
  const map = getMap()
  if (!map) {
    return null
  }
  const target = map.latLngToContainerPoint([lat, lon])
  let best = null
  let bestDistance = 14
  for (const item of analysisPointsInRange.value) {
    if (!Number.isFinite(item.lon) || !Number.isFinite(item.lat)) {
      continue
    }
    const point = map.latLngToContainerPoint([item.lat, item.lon])
    const distance = target.distanceTo(point)
    if (distance < bestDistance) {
      bestDistance = distance
      best = item
    }
  }
  return best
}

/**
 * 点击地图上某个高亮设施：
 * 已生成服务区时，单独算这一个设施的服务区并用红色画在最上层（其它面不变），
 * 这样"同类设施一堆同色面"里能看清具体某个设施覆盖到哪。
 */
async function handlePickFacilityForArea(item) {
  flyToFeature(item)
  if (!hasServiceArea.value || !item || !Number.isFinite(item.lon) || !Number.isFinite(item.lat)) {
    return
  }
  const pad = 0.0006 // ≈66 m，只框住这一个设施
  const bbox = `${item.lon - pad},${item.lat - pad},${item.lon + pad},${item.lat + pad}`
  analysisMessage.value = `正在单独计算「${item.name}」的 ${serviceAreaThreshold.value} 分钟范围...`
  try {
    const res = await runServiceArea({
      categoryL2: analysisCategoryL2.value,
      travelMode: serviceAreaMode.value,
      thresholds: [Number(serviceAreaThreshold.value)],
      bbox,
    })
    const area = res.areas && res.areas[0]
    const map = getMap()
    const Leaflet = globalThis.L
    if (!map || !Leaflet || !area || !area.feature) {
      analysisMessage.value = `「${item.name}」周边没有可用路网，无法单独成圈`
      return
    }
    if (focusAreaLayer) {
      map.removeLayer(focusAreaLayer)
      focusAreaLayer = null
    }
    focusAreaLayer = Leaflet.geoJSON(area.feature, {
      style: { color: '#DC2626', weight: 2.5, fillColor: '#DC2626', fillOpacity: 0.3 },
      interactive: false,
    }).addTo(map)
    if (typeof focusAreaLayer.bringToFront === 'function') {
      focusAreaLayer.bringToFront()
    }
    const covered = res.summary.totalCommunity - res.summary.uncoveredCount
    analysisMessage.value = `「${item.name}」${serviceAreaThreshold.value} 分钟覆盖 ${covered} / ${res.summary.totalCommunity} 个小区（红色范围），其它设施的范围保持不变`
  } catch (e) {
    analysisMessage.value = `单独计算失败: ${e.message}`
  }
}

// 分析对象说明文案（让用户点按钮前就知道"分析的是谁、多少个点"）
const analysisTargetText = computed(() => {
  if (!analysisCategory.value) {
    return '未选择 —— 请先选定设施大类'
  }
  const l1 = dict.value.categories.find((item) => item.l1 === analysisCategory.value)
  const l2 = analysisL2Options.value.find((item) => item.l2 === analysisCategoryL2.value)
  const name = l2 ? `${l1 ? l1.l1Name : analysisCategory.value} / ${l2.l2Name}` : l1 ? l1.l1Name : analysisCategory.value
  const inRange = analysisPointsInRange.value.length
  const scope = analysisBbox.value ? `，范围内 ${inRange} 个` : ''
  return `${name}，共 ${analysisPoints.value.length} 个设施点${scope}`
})

// 缓冲区要有类别、有设施点，还要有起点（以"我的位置"为圆心）
const canRunBuffer = computed(
  () => analysisCategory.value !== '' && analysisPoints.value.length > 0 && originPoint.value !== null,
)
const canRunCategoryAnalysis = computed(
  () => analysisCategoryL2.value !== '' && analysisPointsInRange.value.length > 0,
)

// 选范围：两次地图点击定矩形，服务区只对该范围内的设施做
function startPickRange() {
  clearMeasure()
  queryMode.value = null
  isPickingOrigin.value = false
  isPickingRange.value = true
  rangeClicks.value = []
  analysisBbox.value = null
  const map = getMap()
  if (rangeLayer && map) {
    map.removeLayer(rangeLayer)
    rangeLayer = null
  }
  ElMessage.info('请在地图上依次点击矩形的两个对角')
}

/** 把当前范围画到地图上（虚线浅蓝矩形，不参与点击） */
function drawAnalysisRange() {
  const map = getMap()
  const Leaflet = globalThis.L
  if (!map || !Leaflet) {
    return
  }
  if (rangeLayer) {
    map.removeLayer(rangeLayer)
    rangeLayer = null
  }
  const box = analysisBbox.value
  if (!box) {
    return
  }
  rangeLayer = Leaflet.rectangle(
    [[box.s, box.w], [box.n, box.e]],
    {
      color: '#0ea5e9',
      weight: 2,
      dashArray: '6 4',
      fillColor: '#0ea5e9',
      fillOpacity: 0.06,
      interactive: false,
    },
  ).addTo(map)
}

function clearRange() {
  const map = getMap()
  if (rangeLayer && map) {
    map.removeLayer(rangeLayer)
  }
  rangeLayer = null
  if (focusAreaLayer && map) {
    map.removeLayer(focusAreaLayer)
  }
  focusAreaLayer = null
  analysisBbox.value = null
  rangeClicks.value = []
  // 范围没了，之前为预览高亮的设施恢复原样
  highlightFacilities([])
}

// 分析对象/范围变化时同步框内高亮，并保持红环可点击
watch([analysisCategory, analysisCategoryL2, analysisBbox], () => {
  if (analysisBbox.value && analysisPointsInRange.value.length > 0) {
    highlightFacilities(analysisPointsInRange.value, handlePickFacilityForArea)
  }
})

// 选点：进入拾取模式，下一次地图点击即为起点
function startPickOrigin() {
  clearMeasure()
  queryMode.value = null // 与框选/周边互斥，避免一次点击触发两套逻辑
  isPickingRange.value = false
  isPickingOrigin.value = true
  ElMessage.info('请在地图上点击你要分析的位置（家 / 公司）')
}

function setOrigin(point) {
  originPoint.value = { lon: point.lon, lat: point.lat }
  analysisDetailList.value = [] // 换了起点，旧的最近设施清单作废
  const map = getMap()
  const Leaflet = globalThis.L
  if (!map || !Leaflet) {
    return
  }
  if (originMarker) {
    map.removeLayer(originMarker)
    originMarker = null
  }
  originMarker = Leaflet.marker([point.lat, point.lon], {
    // 图标是 Leaflet 动态插入的 DOM，拿不到 scoped 样式，所以这里用内联样式
    icon: Leaflet.divIcon({
      className: 'origin-icon',
      html:
        '<span style="display:block;box-sizing:border-box;width:14px;height:14px;margin:3px;border-radius:50%;background:#f97316;border:3px solid #fff;box-shadow:0 0 0 2px rgba(249,115,22,.45)"></span>',
      iconSize: [20, 20],
      iconAnchor: [10, 10],
    }),
    interactive: false,
    zIndexOffset: 1200,
  }).addTo(map)
  originMarker.bindTooltip('我的位置', { permanent: true, direction: 'top', offset: [0, -8] })
}

function clearOrigin() {
  const map = getMap()
  if (originMarker && map) {
    map.removeLayer(originMarker)
  }
  originMarker = null
  originPoint.value = null
  analysisDetailList.value = []
  // 起点已删，先前压暗的设施层恢复原样
  highlightFacilities([])
}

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

let workspaceInitialized = false

async function initWorkspace() {
  if (workspaceInitialized || !auth.isLoggedIn) {
    return
  }
  workspaceInitialized = true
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
    workspaceInitialized = false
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
    const { counts, facilities } = await loadFacilityLayers()
    facilityCounts.value = counts
    // 分析对象按类别取点用（与图层同一份缓存，避免再请求）
    analysisFacilities.value = facilities
    applyLayerState()
    ElMessage.success(`设施点加载完成：${Object.values(counts).reduce((sum, n) => sum + n, 0)} 条`)
  } catch (err) {
    console.error('设施点图层加载失败:', err)
    ElMessage.error('设施图层加载失败，请检查地图服务')
  }

  // 居住点图层（可达性分数的统计单元）：默认收起，图层树勾选即显示
  await loadResidentialLayer()
}

onMounted(async () => {
  await initWorkspace()
})

watch(
  () => auth.isLoggedIn,
  async (loggedIn) => {
    if (loggedIn && !workspaceInitialized) {
      await nextTick()
      await initWorkspace()
    }
  },
)

// 第一次进「分析」时，若检索面板已经选过类别，就顺手继承过来，省得再选一遍
watch(activeTab, (tab) => {
  if (tab === 'analysis' && !analysisCategory.value && selectedCategory.value) {
    analysisCategory.value = selectedCategory.value
    analysisCategoryL2.value = selectedCategoryL2.value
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
  const layer = mapStore.getLayerById(layerId)
  // 底图组走多底图叠加通道：可以同时开影像 + 本地切片，不同于普通图层的 toggleLayer
  if (layer && layer.group === 'basemap') {
    mapStore.setLayerVisible(layerId, visible)
    // store 会拒绝关闭最后一层底图，以它的结果为准，避免"勾掉了但地图还在"
    if (mapStore.getLayerById(layerId).visible !== visible) {
      return
    }
    toggleBasemap(layer.basemapId, visible)
    return
  }
  toggleLayer(layerId, visible)
}

function handleOpacityChange({ layerId, opacity }) {
  changeOpacity(layerId, opacity)
}

// 名称查询命中后，把结果反查回四个下拉：用户只输了名字，也应看到该设施的实际归属
// 规则：某字段在结果集内取值唯一才回填；跨类/跨区（取值不一致）时保留用户当前选择
function syncFiltersFromResults(list) {
  if (!Array.isArray(list) || list.length === 0) {
    return
  }
  const uniqueValue = (key) => {
    const values = new Set(
      list.map((item) => (item[key] === null || item[key] === undefined ? '' : String(item[key]))),
    )
    // undefined = 取值不一致，不回填（null 与 '' 归一为空串，视作"无此归属"）
    return values.size === 1 ? [...values][0] : undefined
  }
  const l1 = uniqueValue('categoryL1')
  if (l1 !== undefined) {
    // 用字典里的码值赋给 select，保证与 option 的取值完全一致
    selectedCategory.value = dict.value.categories.some((cat) => cat.l1 === l1) ? l1 : ''
  }
  const l2 = uniqueValue('categoryL2')
  if (l2 !== undefined) {
    // categoryL2Options 随 selectedCategory 联动，这里读到的是刚回填后的大类
    selectedCategoryL2.value = categoryL2Options.value.some((child) => child.l2 === l2) ? l2 : ''
  }
  const district = uniqueValue('districtCode')
  if (district !== undefined) {
    const hit = dict.value.districts.find((item) => item.code === district)
    selectedDistrict.value = hit ? hit.code : ''
  }
  const street = uniqueValue('streetCode')
  if (street !== undefined) {
    // streetOptions 随 selectedDistrict 联动，这里读到的是刚回填后的行政区
    const hit = streetOptions.value.find((item) => item.code === street)
    selectedStreet.value = hit ? hit.code : ''
  }
  autoFilledFilters.value = {
    category: selectedCategory.value,
    categoryL2: selectedCategoryL2.value,
    district: selectedDistrict.value,
    street: selectedStreet.value,
  }
}

// 用户重新输入名称时，若四个下拉仍是上次查询自动回填的值（本人没动过），清空它们。
// 否则会拿旧区/旧类去筛新名字，换一个区的设施必然查不到。
function clearAutoFilledFilters() {
  const snapshot = autoFilledFilters.value
  if (!snapshot) {
    return
  }
  const untouched =
    snapshot.category === selectedCategory.value &&
    snapshot.categoryL2 === selectedCategoryL2.value &&
    snapshot.district === selectedDistrict.value &&
    snapshot.street === selectedStreet.value
  if (untouched) {
    selectedCategory.value = ''
    selectedCategoryL2.value = ''
    selectedDistrict.value = ''
    selectedStreet.value = ''
  }
  autoFilledFilters.value = null
}

// 设施检索处理（FR-M2-01：条件写入 filterStore，由模块统一组装）
async function handleSearch({ locate = true, resetPage = true } = {}) {
  // 点"查询设施"时收起联想下拉与无匹配提示
  isSuggestOpen.value = false
  suggestHint.value = ''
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
    // 新查询（非翻页）命中后，四个下拉跟随结果显示该设施的实际分类/区/街道
    if (resetPage && res.list && res.list.length > 0) {
      syncFiltersFromResults(res.list)
    }
    // 命中后在地图上高亮本页结果，否则 5000+ 点里分不清哪几个是查到的
    const hl = highlightFacilities(searchResults.value)
    if (hl.count > 0 && resultTotal.value > hl.count) {
      ElMessage.success(`本页 ${hl.count} 条已在地图上标出，共 ${resultTotal.value} 条`)
    }
    // 命中后把视野对准结果：多个结果缩放到全部可见，单个结果 flyTo 定位
    if (locate && hl.count > 0) {
      const activeMap = getMap()
      if (hl.count > 1 && activeMap && hl.bounds && hl.bounds.isValid()) {
        const size = typeof activeMap.getSize === 'function' ? activeMap.getSize() : { x: 400, y: 400 }
        const padX = Math.min(48, Math.max(8, Math.floor(size.x * 0.12)))
        const padY = Math.min(48, Math.max(8, Math.floor(size.y * 0.12)))
        activeMap.fitBounds(hl.bounds, { padding: [padY, padX], maxZoom: 15 })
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
let suggestSeq = 0

async function handleSuggestInput() {
  // 重新输入名称：清掉上次查询自动回填的下拉（用户手动改过的不动）
  clearAutoFilledFilters()
  const seq = ++suggestSeq
  const kw = keyword.value
  const { list, failed } = await suggest(kw)
  // suggest 的防抖会让"被覆盖的那次调用"立刻以空列表返回，用序号丢弃过期结果，
  // 否则旧响应会把新输入刚拉出来的候选关掉、或误报"无匹配"
  if (seq !== suggestSeq) {
    return
  }
  const inArea = new Set((dict.value.districts || []).map((d) => d.name))
  const filtered = inArea.size > 0 ? list.filter((item) => inArea.has(item.district)) : list
  suggestList.value = filtered
  isSuggestOpen.value = filtered.length > 0
  const trimmed = kw.trim()
  // 分别提示"名称没匹配"与"联想服务不可用"，别让服务故障看起来像用户打错字
  if (failed) {
    suggestHint.value = '联想服务暂时不可用，可直接输入名称后点「查询设施」'
  } else if (!isSuggestOpen.value && trimmed.length >= 2 && trimmed.length <= 30) {
    suggestHint.value = `研究区内没有名称包含「${trimmed}」的设施，请检查名称是否输入有误`
  } else {
    suggestHint.value = ''
  }
}

// 选中联想候选：先把输入框回填为选中名称（否则仍拿手打的关键字去查，必然查不到），
// 再用该名称检索一次让右侧列表/高亮同步；候选不在设施库时仅按坐标定位（FR-M2-05 规则 4）
async function handleSelectSuggest(item) {
  isSuggestOpen.value = false
  suggestList.value = []
  suggestHint.value = ''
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
  if (isMeasuring()) {
    return
  }
  const lon = event.latlng.lng
  const lat = event.latlng.lat
  // 拾取分析范围优先：两次点击定矩形，不触发查询
  if (isPickingRange.value) {
    rangeClicks.value.push([lon, lat])
    if (rangeClicks.value.length < 2) {
      ElMessage.info('已记录第一个角点，请点击对角')
      return
    }
    const [[lonA, latA], [lonB, latB]] = rangeClicks.value
    const box = {
      w: Math.min(lonA, lonB),
      e: Math.max(lonA, lonB),
      s: Math.min(latA, latB),
      n: Math.max(latA, latB),
    }
    analysisBbox.value = box
    isPickingRange.value = false
    rangeClicks.value = []
    drawAnalysisRange()
    // 还没选分析对象时，自动选中框内数量最多的那一类，框选与设施立刻对上
    if (!analysisCategory.value) {
      const first = rangeFacilityGroups.value[0]
      if (first) {
        pickRangeCategory(first)
        ElMessage.success(`已设定分析范围，并选中框内最多的「${first.name}」（${first.count} 个）`)
        return
      }
    }
    ElMessage.success('已设定分析范围')
    return
  }
  // 拾取分析起点优先：这次点击只用来定"我的位置"，不触发任何查询
  if (isPickingOrigin.value) {    isPickingOrigin.value = false
    setOrigin({ lon, lat })
    ElMessage.success('已设为分析起点')
    return
  }
  // 分析页已生成服务区时，点到某个高亮设施 = 单独看它的覆盖范围
  // （设施点是 divIcon，层级压在红环之上，红环自身的 click 会被挡住，这里兜底）
  if (!queryMode.value && hasServiceArea.value && analysisBbox.value) {
    const picked = findFacilityAt(lon, lat)
    if (picked) {
      handlePickFacilityForArea(picked)
      return
    }
  }
  // 有框选但还没生成服务区：点设施给个明确指引，别让人以为按钮失灵
  if (!queryMode.value && analysisBbox.value && !hasServiceArea.value) {
    const picked = findFacilityAt(lon, lat)
    if (picked) {
      ElMessage.info('请先点「生成网络服务区」，再点设施查看它单独的覆盖范围')
      return
    }
  }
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
      const res = await queryByClick({ lon, lat, tolerancePx: 8 })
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
async function handleThemeChange(mode) {
  themeMode.value = mode
  try {
    if (mode === 'category') {
      clearHeatmap()
      clearCluster()
      clearClassBreaks()
      eventBus.emit(EVENTS.THEME_CHANGE, { mode: 'category', params: {} })
      // 分类符号本身就是设施点的基础渲染，切换时视觉变化可能很小，
      // 给一条明确回执，避免"点了没反应"的错觉
      ElMessage.info('已切回分类符号：设施点按五类颜色与形状显示')
    } else if (mode === 'classBreaks') {
      clearHeatmap()
      clearCluster()
      // 边界要素冷查询在 IGServer 上要 7s 左右，没有 loading 会被当成"点了没反应"
      const loading = ElLoading.service({
        lock: true,
        text: '正在生成分级设色…',
        background: 'rgba(255, 255, 255, 0.6)',
      })
      try {
        // 分级设色由模块拉取 API-04 与边界要素；区间文本经 THEME_CHANGE 写入图例。
        // 必须 await：异步失败（边界服务异常等）否则会变成 unhandled rejection，
        // 界面既不报错也不变色，用户只会看到"点了没反应"。
        const result = await applyClassBreaks({ level: classLevel.value, metric: classMetric.value })
        if (!result) {
          return
        }
        const unitText = classLevel.value === 'street' ? '街道' : '区'
        ElMessage.success(`分级设色已生成：${result.breaks.length - 1} 级，覆盖${unitText}边界`)
      } finally {
        loading.close()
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
      const res = highlightCategory(params.data.code)
      if (res.highlighted) {
        ElMessage.info(`已高亮「${params.data.name}」，再次点击恢复全部`)
      } else {
        ElMessage.info('已恢复全部五类设施显示')
      }
    } else if (params.seriesType === 'bar' && params.data && params.data.code) {
      const center = DISTRICT_CENTERS[params.data.code]
      locateDistrict(params.data.code, center)
      ElMessage.info(`已定位至${params.name || params.data.code}`)
    }
  } catch (err) {
    console.error('图表联动失败:', err)
    ElMessage.error('联动失败：' + (err.message || '地图尚未就绪'))
  }
}

async function handleToggleFullscreen() {
  isFullscreen.value = await toggleFullscreen()
}

function enterSpatialQueryMode(mode) {
  clearMeasure()
  queryMode.value = mode
  if (mode === 'rect') {
    rectClicks.value = []
    ElMessage.info('框选模式：依次点击矩形两个对角')
  } else {
    ElMessage.info('周边模式：点击地图取中心')
  }
  isPickingOrigin.value = false
  isPickingRange.value = false
}

// 空间分析运行（R5 的 T-049/050/051，保持原有装配）
// 分析对象一律取「分析对象」里选定的类别（FR-M4-01/02/04 的 category 入参都是必填），
// 不再用 searchResults 或硬编码的点兜底——那会让界面显示一个和用户选择无关的结果。
function handleRunBuffer() {
  if (!originPoint.value) {
    analysisMessage.value = '请先在「分析起点」里选一个位置（家 / 公司），缓冲区以它为中心'
    return
  }
  if (!analysisCategory.value) {
    analysisMessage.value = '请先在「分析对象」选定设施大类'
    return
  }
  const facilities = analysisPoints.value
  if (facilities.length === 0) {
    analysisMessage.value = '所选分析对象没有设施点，请调整大类/中类'
    return
  }
  const radius = Number(bufferRadius.value)
  analysisMessage.value = `正在统计起点 ${radius} 米范围内的设施...`
  try {
    const res = buildOriginBuffer({ origin: originPoint.value, radius, facilities })
    // 圆面渲染 + 圈内设施高亮（其余设施压暗，一眼看出范围内的有没有）
    const layer = renderBufferLayer({ featureCollection: res.featureCollection })
    addAnalysisResult({
      id: `buffer-${Date.now()}`,
      type: 'buffer',
      name: `缓冲区 (${radius}m)`,
      layer,
      geojson: res.featureCollection,
      stats: { insideCount: res.inside.length },
    })
    highlightFacilities(res.inside)
    analysisDetailList.value = res.nearest
    // byCategory 的键是中类码，这里翻成中文再展示
    const cat = dict.value.categories.find((item) => item.l1 === analysisCategory.value)
    const nameOf = (code) => cat?.children.find((child) => child.l2 === code)?.l2Name || code
    const categoryText = Object.entries(res.byCategory)
      .map(([code, count]) => `${nameOf(code)} ${count} 个`)
      .join('、')
    analysisMessage.value =
      res.inside.length > 0
        ? `${radius} 米范围内共 ${res.inside.length} 个设施（${categoryText}）；最近「${res.nearest[0].name}」约 ${res.nearest[0].distanceM} 米`
        : `${radius} 米范围内没有该类设施，可调大半径或换个位置`
  } catch (e) {
    analysisMessage.value = `缓冲区分析失败: ${e.message}`
  }
}

// 服务区分析运行
async function handleRunServiceArea() {
  if (!canRunCategoryAnalysis.value) {
    analysisMessage.value = analysisBbox.value
      ? '所选范围内的该类设施为 0 个，请换一类设施或扩大范围'
      : '网络服务区需要指定设施中类，请先在「分析对象」选择中类'
    return
  }
  const scopeText = analysisBbox.value ? `（范围内 ${analysisPointsInRange.value.length} 个设施为中心）` : ''
  analysisMessage.value = `正在请求网络服务区${scopeText}...`
  try {
    const res = await runServiceArea({
      categoryL2: analysisCategoryL2.value,
      travelMode: serviceAreaMode.value,
      thresholds: [Number(serviceAreaThreshold.value)],
      ...(analysisBbox.value
        ? {
            bbox: `${analysisBbox.value.w},${analysisBbox.value.s},${analysisBbox.value.e},${analysisBbox.value.n}`,
          }
        : {}),
    })
    const layer = renderServiceAreaLayer(res)
    hasServiceArea.value = true
    // 新总览生成后，之前单独选中的红圈作废
    const map = getMap()
    if (focusAreaLayer && map) {
      map.removeLayer(focusAreaLayer)
      focusAreaLayer = null
    }
    const modeText = serviceAreaMode.value === 'WALK' ? '步行' : '车行'
    addAnalysisResult({
      id: `sa-${Date.now()}`,
      type: 'serviceArea',
      name: `服务区 (${modeText} ${serviceAreaThreshold.value}min)`,
      layer,
      geojson: {
        type: 'FeatureCollection',
        features: res.areas.map((a) => a.feature).filter(Boolean),
      },
    })
    // 有起点时直接回答居民最关心的问题：我这地方在不在覆盖圈里
    let originText = ''
    if (originPoint.value) {
      const hit = isPointInAreas(res, originPoint.value, Number(serviceAreaThreshold.value))
      originText = hit.threshold === null
        ? ''
        : hit.covered
          ? `；你的位置在 ${hit.threshold} 分钟覆盖范围内`
          : `；你的位置不在 ${hit.threshold} 分钟覆盖范围内`
    }
    analysisMessage.value = `服务区生成成功：总小区 ${res.summary.totalCommunity}，未覆盖 ${res.summary.uncoveredCount}${originText}`
    ElMessage.success(analysisMessage.value)
  } catch (e) {
    // 2002 常见原因是框内设施吸附不到路网（步行网覆盖不足），直接给可操作的提示
    const hint =
      e && e.code === 2002
        ? '（该范围内的设施未能吸附到路网，建议扩大范围或改用「车行」）'
        : e && e.code === 2001
          ? '（范围内没有该类设施，请换一类或扩大范围）'
          : ''
    analysisMessage.value = `服务区请求失败: ${e.message}${hint}`
  }
}

// 2SFCA 可达性运行
async function handleRunAccessibility() {
  if (!canRunCategoryAnalysis.value) {
    analysisMessage.value = '可达性分析需要指定设施中类，请先在「分析对象」选择中类'
    return
  }
  analysisMessage.value = '正在执行 2SFCA 可达性分析...'
  try {
    const districtCode = analysisDistrict.value || undefined
    // 框选范围优先：有框就交给后端裁，避免「选了范围却算全城」
    const bbox = analysisBbox.value
      ? [analysisBbox.value.w, analysisBbox.value.s, analysisBbox.value.e, analysisBbox.value.n].join(',')
      : undefined
    const res = await runAccessibility({
      categoryL2: analysisCategoryL2.value,
      thresholdMinutes: Number(accessThreshold.value),
      decay: accessDecay.value,
      districtCode,
      bbox,
    })
    if (!res.success) {
      analysisMessage.value = bbox
        ? `${res.message}（框选范围内可能没有该中类设施或居住点，换个中类或扩大范围再试）`
        : res.message
      return
    }
    const layer = renderAccessibilityLayer(res)
    const districtName = districtCode
      ? (dict.value.districts.find((d) => d.code === districtCode) || {}).name || districtCode
      : '三区全域'
    const scopeName = bbox ? `${districtName}·框选范围` : districtName
    addAnalysisResult({
      id: `access-${Date.now()}`,
      type: 'accessibility',
      name: `可达性 ${scopeName} (${accessThreshold.value}min)`,
      layer,
      geojson: res.featureCollection,
      stats: res.stats,
    })
    // 有起点时补充"你家附近这个居住点的分级"
    let originText = ''
    if (originPoint.value) {
      const near = nearestResult(res, originPoint.value)
      if (near) {
        originText = `；起点附近 ${near.distanceM} 米的居住点（${near.unitName || near.unitCode}）为 ${near.level} 级，得分 ${near.score}`
      }
    }
    accessLegendItems.value = (res.breakLabels || []).map((rangeText, idx) => ({
      level: idx + 1,
      color: ACCESS_LEVEL_COLORS[idx] || ACCESS_LEVEL_COLORS[ACCESS_LEVEL_COLORS.length - 1],
      rangeText,
    }))
    analysisMessage.value = `可达性计算完成（${scopeName}，${res.results.length} 个居住点）：最高分 ${res.stats.max}，平均分 ${res.stats.mean}${originText}`
    ElMessage.success(analysisMessage.value)
  } catch (e) {
    analysisMessage.value = `可达性计算失败: ${e.message}`
  }
}

// 一键清除分析结果
function handleClearAnalysis() {
  clearAllAnalysisResults()
  // 恢复被缓冲区分析压暗的设施层，并清掉起点清单与单设施红圈
  highlightFacilities([])
  const map = getMap()
  if (focusAreaLayer && map) {
    map.removeLayer(focusAreaLayer)
  }
  focusAreaLayer = null
  hasServiceArea.value = false
  analysisDetailList.value = []
  accessLegendItems.value = []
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
  <!-- 未登录只渲染登录页；登录成功后整页刷新，保证地图与数据按登录态初始化 -->
  <LoginView v-if="!auth.isLoggedIn" @success="handleLoginSuccess" />
  <div v-else class="app-layout">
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
        <button type="button" class="btn" title="全屏切换" @click="handleToggleFullscreen">{{ isFullscreen ? '退出全屏' : '全屏' }}</button>
        <button type="button" class="btn btn-primary" title="导出地图截图" @click="screenshot">截图</button>
      </div>
      <div class="user-area">
        <span class="user-avatar">{{ auth.initial }}</span>
        <span class="user-name">{{ auth.displayName }}</span>
        <button type="button" class="btn" title="退出登录" @click="handleLogout">退出</button>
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
                <div v-else-if="suggestHint" class="suggest-empty">{{ suggestHint }}</div>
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
                @click="enterSpatialQueryMode('rect')"
              >
                框选查询
              </button>
              <button
                type="button"
                class="btn"
                :class="{ 'btn-primary': queryMode === 'nearby' }"
                @click="enterSpatialQueryMode('nearby')"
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
            <!-- 分析起点：用户在地图上点选家/公司，后续分析围绕它进行 -->
            <section class="analysis-section analysis-origin-box">
              <h4>分析起点（家 / 公司）</h4>
              <div class="form-row origin-actions">
                <button type="button" class="btn" :class="{ 'btn-primary': isPickingOrigin }" @click="startPickOrigin">
                  {{ isPickingOrigin ? '请在地图上点击…' : originPoint ? '重新选点' : '在地图上选点' }}
                </button>
                <button v-if="originPoint" type="button" class="btn" @click="clearOrigin">清除</button>
              </div>
              <div v-if="originPoint" class="analysis-target-text">
                起点：{{ originPoint.lon.toFixed(6) }}, {{ originPoint.lat.toFixed(6) }}
              </div>
              <div v-else class="analysis-target-hint">点选你关心的位置（家、公司），缓冲区与结论都以它为中心</div>
            </section>

            <section class="analysis-section analysis-target-box">
              <h4>分析对象</h4>
              <div class="form-row">
                <label>设施大类:</label>
                <select v-model="analysisCategory" class="select-field small" @change="analysisCategoryL2 = ''">
                  <option value="">请选择大类</option>
                  <option v-for="cat in dict.categories" :key="cat.l1" :value="cat.l1">{{ cat.l1Name }}</option>
                </select>
              </div>
              <div class="form-row">
                <label>设施中类:</label>
                <select v-model="analysisCategoryL2" class="select-field small" :disabled="!analysisCategory">
                  <option value="">全部中类</option>
                  <option v-for="child in analysisL2Options" :key="child.l2" :value="child.l2">{{ child.l2Name }}</option>
                </select>
              </div>
              <div class="analysis-target-text">{{ analysisTargetText }}</div>
              <div class="analysis-target-hint">缓冲区统计起点周边的该类设施；服务区与可达性需要再选定中类</div>
            </section>

            <!-- 分析范围：服务区只对框内设施做、可达性只算框内居住点，避免拿全域结果当局部结论 -->
            <section class="analysis-section">
              <h4>分析范围（服务区 / 可达性用）</h4>
              <div class="form-row origin-actions">
                <button type="button" class="btn" :class="{ 'btn-primary': isPickingRange }" @click="startPickRange">
                  {{ isPickingRange ? '请在地图上点两个对角…' : analysisBbox ? '重新框选' : '在地图上框选' }}
                </button>
                <button v-if="analysisBbox" type="button" class="btn" @click="clearRange">清除</button>
              </div>
              <div v-if="analysisBbox" class="analysis-target-text">
                范围：{{ analysisBbox.w.toFixed(4) }}, {{ analysisBbox.s.toFixed(4) }} ~
                {{ analysisBbox.e.toFixed(4) }}, {{ analysisBbox.n.toFixed(4) }}
              </div>
              <div v-else class="analysis-target-hint">
                不框选 = 整个研究区；框选后服务区只以框内设施为中心、可达性只统计框内居住点
              </div>

              <!-- 框内有哪些设施：点一下即设为分析对象，省得再去下拉里翻 -->
              <div v-if="rangeFacilityGroups.length" class="range-groups">
                <div class="range-groups-title">框内设施（点击选用）</div>
                <div class="range-chips">
                  <button
                    v-for="group in rangeFacilityGroups"
                    :key="group.code"
                    type="button"
                    class="range-chip"
                    :class="{ 'range-chip-active': group.l2 === analysisCategoryL2 && group.l1 === analysisCategory }"
                    @click="pickRangeCategory(group)"
                  >
                    {{ group.name }}<span class="range-chip-count">{{ group.count }}</span>
                  </button>
                </div>
              </div>
              <div v-else-if="analysisBbox" class="analysis-target-hint">框内没有设施，换个位置或扩大范围</div>
            </section>

            <section class="analysis-section">
              <h4>M4 缓冲区分析（以起点为圆心）</h4>
              <div class="form-row">
                <label>半径(米):</label>
                <input v-model.number="bufferRadius" type="number" min="100" max="5000" step="100" class="input-field small" />
              </div>
              <button
                type="button"
                class="btn btn-primary btn-block"
                :disabled="!canRunBuffer"
                :title="canRunBuffer ? '' : '请先选分析起点并选择设施大类'"
                @click="handleRunBuffer"
              >
                统计范围内的设施
              </button>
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
              <button
                type="button"
                class="btn btn-primary btn-block"
                :disabled="!canRunCategoryAnalysis"
                :title="canRunCategoryAnalysis ? '' : '请先选择分析对象的中类'"
                @click="handleRunServiceArea"
              >
                生成网络服务区
              </button>
            </section>

            <section class="analysis-section">
              <h4>M4 2SFCA 可达性分析</h4>
              <div class="form-row">
                <label>分析范围:</label>
                <select v-model="analysisDistrict" class="select-field small">
                  <option value="">三区全域</option>
                  <option v-for="dist in dict.districts" :key="dist.code" :value="dist.code">{{ dist.name }}</option>
                </select>
              </div>
              <!-- 框选范围对可达性同样生效，这里显式回显，避免"框了但看起来没框" -->
              <div class="analysis-target-text">
                {{ analysisBbox
                  ? `框选范围：${analysisBbox.w.toFixed(4)}, ${analysisBbox.s.toFixed(4)} ~ ${analysisBbox.e.toFixed(4)}, ${analysisBbox.n.toFixed(4)}（与上方行政区取交集）`
                  : '未框选：按上方行政区计算全域居住点' }}
              </div>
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
              <button
                type="button"
                class="btn btn-primary btn-block"
                :disabled="!canRunCategoryAnalysis"
                :title="canRunCategoryAnalysis ? '' : '请先选择分析对象的中类'"
                @click="handleRunAccessibility"
              >
                计算可达性
              </button>
            </section>

            <!-- 缓冲区分析后的最近设施清单 -->
            <section v-if="analysisDetailList.length" class="analysis-section">
              <h4>最近的设施</h4>
              <ul class="analysis-detail-list">
                <li
                  v-for="item in analysisDetailList"
                  :key="item.facCode || item.name"
                  @click="flyToFeature(item)"
                >
                  <span class="detail-name">{{ item.name }}</span>
                  <span class="detail-distance">{{ item.distanceM }} m</span>
                </li>
              </ul>
            </section>

            <div class="analysis-actions">
              <button type="button" class="btn btn-danger btn-block" @click="handleClearAnalysis">一键清除全部成果</button>
              <div v-if="analysisMessage" class="status-msg">{{ analysisMessage }}</div>
              <div v-if="accessLegendItems.length" class="access-legend-box">
                <div class="access-legend-title">2SFCA 可达性五级图例（绿深 = 可达性高）</div>
                <div v-for="item in accessLegendItems" :key="item.level" class="access-legend-row">
                  <span class="access-legend-dot" :style="{ background: item.color }" />
                  <span>{{ item.level }} 级：{{ item.rangeText }}</span>
                </div>
              </div>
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
  z-index: 2100;
}
.brand-title {
  font-weight: 600;
  font-size: 16px;
}
.map-toolbar {
  display: flex;
  gap: 6px;
}
/* 顶栏用户区：头像 + 显示名 + 退出 */
.user-area {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: 12px;
  padding-left: 12px;
  border-left: 1px solid #334155;
}
.user-avatar {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: #7c3aed;
  color: #ffffff;
  font-size: 12px;
  font-weight: 600;
  display: flex;
  align-items: center;
  justify-content: center;
}
.user-name {
  font-size: 12px;
  color: #cbd5e1;
  max-width: 96px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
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
/* 分析对象：整块高亮，提醒"先选对象再分析" */
.analysis-target-box {
  background: #f0f7ff;
  border-color: #dbeafe;
}
.analysis-target-text {
  margin-top: 6px;
  font-size: 12px;
  color: #2563eb;
  line-height: 1.5;
}
.analysis-target-hint {
  margin-top: 2px;
  font-size: 11px;
  color: #94a3b8;
  line-height: 1.5;
}
/* 框内设施清单：点选即成为分析对象 */
.range-groups {
  margin-top: 8px;
  border-top: 1px dashed #e2e8f0;
  padding-top: 8px;
}
.range-groups-title {
  font-size: 11px;
  color: #64748b;
  margin-bottom: 6px;
}
.range-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 132px;
  overflow-y: auto;
}
.range-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  font-size: 12px;
  color: #0f172a;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 12px;
  cursor: pointer;
}
.range-chip:hover {
  border-color: #2563eb;
  color: #2563eb;
}
.range-chip-active {
  background: #2563eb;
  border-color: #2563eb;
  color: #ffffff;
}
.range-chip-count {
  font-size: 11px;
  opacity: 0.75;
}
/* 分析起点：与"分析对象"区分开，一个定位、一个定类别 */
.analysis-origin-box {
  background: #fff7ed;
  border-color: #fed7aa;
}
.origin-actions {
  gap: 8px;
}
.analysis-detail-list {
  margin: 0;
  padding: 0;
  list-style: none;
}
.analysis-detail-list li {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 0;
  font-size: 12px;
  color: #334155;
  border-bottom: 1px dashed #e2e8f0;
  cursor: pointer;
}
.analysis-detail-list li:hover {
  color: #2563eb;
}
.analysis-detail-list li:last-child {
  border-bottom: none;
}
.detail-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.detail-distance {
  flex: none;
  color: #2563eb;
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
.suggest-empty {
  position: absolute;
  top: 100%;
  left: 0;
  right: 0;
  margin-top: 2px;
  padding: 6px 10px;
  font-size: 12px;
  color: #8a94a6;
  background: #ffffff;
  border: 1px dashed #e2e8f0;
  border-radius: 4px;
  z-index: 600;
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
.access-legend-box {
  margin-top: 8px;
  padding: 8px;
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
  border-radius: 4px;
  font-size: 11px;
  color: #166534;
}
.access-legend-title {
  font-weight: 600;
  margin-bottom: 4px;
}
.access-legend-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 2px 0;
}
.access-legend-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  border: 1px solid #14532d;
  flex: none;
}
@media (max-width: 1200px) {
  .app-left-panel {
    width: 260px;
  }
  .app-chart-panel {
    width: 240px;
  }
}
@media (max-width: 900px) {
  .app-topbar {
    height: auto;
    min-height: 46px;
    flex-wrap: wrap;
    padding: 6px 12px;
    gap: 6px;
  }
  .app-left-panel {
    width: 240px;
  }
  .app-chart-panel {
    display: none;
  }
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
