/**
 * 底图管理（T-041 / FR-M1-06）。
 *
 * 2026-12-03 扩容：原本只有 IGServer 本地切片一层，且"底图"在图层树里不可关闭。
 * 但 `wh_facility_tile` 只切了路网和设施符号，没有底色、地名、水系，地图看起来就是一片灰
 * ——用户看到的"没有底图"就是这个原因，不是图层没加载。现在支持多层底图叠加：
 *
 * | id          | 来源                 | 特点                                     |
 * |-------------|----------------------|------------------------------------------|
 * | gaode-img   | 高德卫星影像（style=6）| 影像打底，看地形/建筑                      |
 * | gaode-vec   | 高德街道图（style=8）  | 有路名、小区名、水系，日常参照首选           |
 * | mapgis      | IGServer 本地切片      | 只画路网+设施符号，叠在最上层补充本地细节      |
 *
 * **坐标纠偏**：高德瓦片是 GCJ-02（火星坐标），项目数据是 EPSG:4490（≈WGS84），
 * 武汉中心实测两者相差 **588m**（东 524m、南 268m；换算到 Web 墨卡托投影是 608m/311m，
 * 即 z16 下 254×130 像素）。若直接套用，设施点会整体落到隔壁街区。
 * 这里不偏移任何业务图层，而是反过来"拉偏底图"：地图网格仍是 WGS84，
 * 只把瓦片图像按纠偏量做**像素级平移**（重写 `_getTilePos`）。
 *
 * 2026-12-03 修正：初版走的是"换瓦片编号"（`getTileUrl` 里把中心点换算成 GCJ 再取图），
 * 这招只能纠正**整数个瓦片**的距离——偏移 588m 在 z13 只相当于 36px，
 * 瓦片编号根本不变，等于没纠；到 z16 偏移跨过一格时会整瓦片跳 527m，反而更错。
 * 正解是像素平移：`shift = project(WGS) - project(GCJ)`，把整层影像往西/北挪
 * 588m 对应的像素数，业务坐标因此一位都不用改。
 *
 * 处理规则 3：同一 id 的底图图层数量恒 ≤ 1（activeLayers 单例表）。
 * 处理规则 6：天地图 Key 从后端 API-08 获取，禁止在前端出现明文（AR-28）。
 */
import { getMap, isMapReady } from '@/core/mapInstance'
import { eventBus, EVENTS } from '@/core/eventBus'
import { IGS_BASE, TILE_SERVICE_NAME, MIN_ZOOM, MAX_ZOOM, BASEMAPS } from '@/config'
import http from '@/api/http'
import { useMapStore } from '@/stores/mapStore'

/** 已挂载的底图图层：basemapId → Leaflet TileLayer（保证同 id 不重复添加） */
const activeLayers = new Map()

/** 来源标注控件引用 */
let labelControl = null

/** 天地图 Key 缓存（自后端获取，前端不落明文常量） */
let tiandituToken = null

/** 高德瓦片地址（矢量 style=8 / 影像 style=6，同一套 Web 墨卡托网格） */
const GAODE_URL = {
  'gaode-vec': 'https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}',
  'gaode-img': 'https://webst0{s}.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}',
}

// ---------------------------------------------------------------- GCJ-02 纠偏

/** 克拉索夫斯基椭球长半轴与第一偏心率平方（GCJ-02 反算用） */
const GCJ_A = 6378245.0
const GCJ_EE = 0.006693421622965943

/**
 * 判断是否在中国境外（境外不做偏移，避免无意义计算）。
 * @param {number} lng 经度
 * @param {number} lat 纬度
 * @returns {boolean} 是否在境外
 */
function outOfChina(lng, lat) {
  return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271
}

/**
 * GCJ-02 纬度偏移分量。
 * @param {number} x lng - 105
 * @param {number} y lat - 35
 * @returns {number} 偏移量
 */
function transformLat(x, y) {
  let ret = -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x))
  ret += ((20 * Math.sin(6 * x * Math.PI) + 20 * Math.sin(2 * x * Math.PI)) * 2) / 3
  ret += ((20 * Math.sin(y * Math.PI) + 40 * Math.sin((y / 3) * Math.PI)) * 2) / 3
  ret += ((160 * Math.sin((y / 12) * Math.PI) + 320 * Math.sin((y * Math.PI) / 30)) * 2) / 3
  return ret
}

/**
 * GCJ-02 经度偏移分量。
 * @param {number} x lng - 105
 * @param {number} y lat - 35
 * @returns {number} 偏移量
 */
function transformLng(x, y) {
  let ret = 300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x))
  ret += ((20 * Math.sin(6 * x * Math.PI) + 20 * Math.sin(2 * x * Math.PI)) * 2) / 3
  ret += ((20 * Math.sin(x * Math.PI) + 40 * Math.sin((x / 3) * Math.PI)) * 2) / 3
  ret += ((150 * Math.sin((x / 12) * Math.PI) + 300 * Math.sin((x / 30) * Math.PI)) * 2) / 3
  return ret
}

/**
 * WGS84 → GCJ-02（标准公开算法）。
 * @param {number} lng 经度
 * @param {number} lat 纬度
 * @returns {[number, number]} [lng, lat]
 */
export function wgs84ToGcj02(lng, lat) {
  if (outOfChina(lng, lat)) {
    return [lng, lat]
  }
  let dLat = transformLat(lng - 105, lat - 35)
  let dLng = transformLng(lng - 105, lat - 35)
  const radLat = (lat / 180) * Math.PI
  let magic = Math.sin(radLat)
  magic = 1 - GCJ_EE * magic * magic
  const sqrtMagic = Math.sqrt(magic)
  dLat = (dLat * 180) / (((GCJ_A * (1 - GCJ_EE)) / (magic * sqrtMagic)) * Math.PI)
  dLng = (dLng * 180) / ((GCJ_A / sqrtMagic) * Math.cos(radLat) * Math.PI)
  return [lng + dLng, lat + dLat]
}

/**
 * 构造"纠偏瓦片图层"：地图网格保持 WGS84，只把瓦片图像整体平移纠偏量。
 * 这样业务图层（设施点、边界、可达性结果）一个坐标都不用改。
 *
 * 平移量按当前瓦片层级的投影坐标算：shift = project(WGS84 中心) − project(GCJ02 中心)，
 * 武汉约 (−254, −130) px @ z16、(−64, −33) px @ z14，即把 GCJ 影像往西、往北各挪，
 * 使"高德上的路口"正好落在"我们数据里的路口"上。
 * 纠偏量在三区范围内变化约 20m（占 588m 的 3%），按中心算一次、按层级缓存即可。
 *
 * @returns {object} TileLayer 子类
 */
export function createGcjTileLayerClass() {
  const L = globalThis.L
  // 版本号参与缓存判断：热更新时全局 L 上残留的是旧子类，不换版本会继续走老逻辑
  const version = 2
  if (L.__GcjTileLayer && L.__GcjTileLayer.__version === version) {
    return L.__GcjTileLayer
  }
  // 这两个钩子在 1.7/1.9 各挂在不同原型上（GridLayer 或 TileLayer），按实际存在的取
  const baseTilePos =
    L.TileLayer.prototype._getTilePos || L.GridLayer.prototype._getTilePos
  const basePixelBounds =
    L.TileLayer.prototype._getTiledPixelBounds || L.GridLayer.prototype._getTiledPixelBounds
  const GcjTileLayer = L.TileLayer.extend({
    /**
     * 取当前瓦片层级的纠偏像素位移（按 zoom 缓存，缩放时重算）。
     * @returns {object} Leaflet Point（瓦片层级像素坐标系的位移）
     */
    _gcjShift() {
      const map = this._map
      const zoom = this._tileZoom
      if (!map || zoom === undefined) {
        return L.point(0, 0)
      }
      if (this._shiftZoom === zoom && this._shift) {
        return this._shift
      }
      const center = map.getCenter()
      const [gcjLng, gcjLat] = wgs84ToGcj02(center.lng, center.lat)
      this._shift = map
        .project(center, zoom)
        .subtract(map.project(L.latLng(gcjLat, gcjLng), zoom))
        .round()
      this._shiftZoom = zoom
      return this._shift
    },

    /**
     * 瓦片像素位置整体平移（Leaflet 默认按未纠偏的 WGS84 网格摆放）。
     * @param {object} coords 瓦片行列号 {x, y, z}
     * @returns {object} 平移后的像素位置
     */
    _getTilePos(coords) {
      return baseTilePos.call(this, coords).add(this._gcjShift())
    },

    /**
     * 可视范围按位移反向平移：瓦片被搬走以后，视口边缘要多取一两列/行才不露灰底。
     * @param {object} center 视图中心
     * @returns {object} 像素范围（Bounds）
     */
    _getTiledPixelBounds(center) {
      const base = basePixelBounds.call(this, center)
      const shift = this._gcjShift()
      const pad = this.getTileSize().x
      return L.bounds(
        base.min.subtract(shift).subtract([pad, pad]),
        base.max.subtract(shift).add([pad, pad]),
      )
    },
  })
  GcjTileLayer.__version = version
  L.__GcjTileLayer = GcjTileLayer
  return GcjTileLayer
}

// ---------------------------------------------------------------- 图层构造

/**
 * 构造 MapGIS 本地瓦片图层（FR-M1-06 处理规则 1，经 /igs 反代，AR-05 禁止直连端口）。
 * IGServer 服务未发布时瓦片 404，地图显示灰底但功能不受阻。
 * @param {object} conf 底图配置项（zIndex / blend）
 * @returns {object} Leaflet TileLayer
 */
function buildMapgisLayer(conf) {
  const url = `${IGS_BASE}/rest/mrms/tile/${TILE_SERVICE_NAME}/{z}/{y}/{x}`
  const layer = globalThis.L.tileLayer(url, {
    minZoom: MIN_ZOOM,
    maxZoom: MAX_ZOOM,
    crossOrigin: true,
    zIndex: conf.zIndex,
  })
  // 切片带不透明白底，叠加时用正片叠底把白底"化掉"，只留黑色路网。
  // 必须在挂载后取容器：getContainer() 在 add 之前返回 undefined。
  if (conf.blend) {
    layer.on('add', () => {
      syncMapgisBlend()
    })
  }
  return layer
}

/**
 * 构造高德图层（矢量/影像），带 GCJ-02 纠偏。
 * @param {'gaode-vec'|'gaode-img'} type 类型
 * @param {number} zIndex 叠加层次
 * @returns {object} Leaflet TileLayer
 */
function buildGaodeLayer(type, zIndex) {
  const GcjTileLayer = createGcjTileLayerClass()
  return new GcjTileLayer(GAODE_URL[type], {
    subdomains: ['1', '2', '3', '4'],
    minZoom: MIN_ZOOM,
    maxZoom: MAX_ZOOM,
    crossOrigin: true,
    zIndex,
  })
}

/**
 * 从后端 API-08 获取天地图 Key（FR-M1-06 处理规则 6）。
 * 失败静默返回 null（不阻塞底图切换，仅天地图类型不可用）。
 * @returns {Promise<string | null>} Key
 */
async function fetchTiandituToken() {
  if (tiandituToken) {
    return tiandituToken
  }
  try {
    const data = await http.get('/meta/dict')
    if (data && data.tiandituToken) {
      tiandituToken = data.tiandituToken
      return tiandituToken
    }
    console.warn('后端未返回天地图 Key，天地图底图暂不可用')
    return null
  } catch (err) {
    console.warn('获取天地图 Key 失败（后端可能未部署），天地图底图暂不可用')
    return null
  }
}

/**
 * 构造天地图图层（矢量/影像）。当前后端 Key 为空，代码保留待配置后启用。
 * @param {'tianditu_vec'|'tianditu_img'} type 类型
 * @param {string} token Key
 * @param {number} zIndex 叠加层次
 * @returns {object} Leaflet TileLayer
 */
function buildTiandituLayer(type, token, zIndex) {
  const layerType = type === 'tianditu_img' ? 'img' : 'vec'
  // 天地图 WMTS：主机为 t0..t7 子域轮询（tiles.tianditu.gov.cn 已无 DNS 记录），
  // 浏览器端 Key 必须由页面发起请求，故前端拼 URL、后端不下发瓦片代理。
  const url =
    `https://t{s}.tianditu.gov.cn/${layerType}_w/wmts?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0` +
    `&LAYER=${layerType}&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles` +
    `&TILECOL={x}&TILEROW={y}&TILEMATRIX={z}&tk=${token}`
  return globalThis.L.tileLayer(url, {
    subdomains: ['0', '1', '2', '3', '4', '5', '6', '7'],
    minZoom: MIN_ZOOM,
    maxZoom: MAX_ZOOM,
    crossOrigin: true,
    zIndex,
  })
}

// ---------------------------------------------------------------- 来源标注

/**
 * 同步 MapGIS 本地切片混合模式：仅在与其他底图叠加时开启正片叠底化掉白底，
 * 单独作为唯一底图时恢复 normal，避免白底与 Leaflet 灰底相乘导致全灰。
 */
function syncMapgisBlend() {
  const layer = activeLayers.get('mapgis')
  const el = layer && layer.getContainer && layer.getContainer()
  if (el) {
    el.style.mixBlendMode = activeLayers.size > 1 ? 'multiply' : 'normal'
  }
}

/**
 * 更新底图来源标注（FR-M1-06 处理规则 5）。叠加多层时合并成一行。
 * @param {object} map Leaflet 地图实例
 */
function updateLabel(map) {
  syncMapgisBlend()
  const L = globalThis.L
  const names = BASEMAPS.filter((item) => activeLayers.has(item.id)).map((item) => item.name)
  const text = names.length > 0 ? `底图来源：${names.join(' + ')}` : '底图来源：无'

  if (labelControl) {
    map.removeControl(labelControl)
    labelControl = null
  }
  const SourceLabel = L.Control.extend({
    options: { position: 'bottomright' },
    onAdd() {
      const div = L.DomUtil.create('div', 'basemap-label')
      div.style.cssText = 'background:rgba(255,255,255,0.85);padding:1px 6px;font-size:11px;color:#606266'
      div.textContent = text
      return div
    },
  })
  labelControl = new SourceLabel()
  labelControl.addTo(map)
}

// ---------------------------------------------------------------- 对外接口

/**
 * 取底图配置。
 * @param {string} basemapId 底图标识
 * @returns {object|undefined} 配置项
 */
function findBasemap(basemapId) {
  return BASEMAPS.find((item) => item.id === basemapId)
}

/**
 * 挂载一层底图（幂等）。
 * @param {string} basemapId 底图标识
 * @returns {Promise<boolean>} 是否成功
 */
export async function addBasemap(basemapId) {
  const map = getMap()
  if (!isMapReady()) {
    console.warn('地图实例未就绪，无法加载底图')
    return false
  }
  const conf = findBasemap(basemapId)
  if (!conf) {
    console.warn(`不支持的底图类型：${basemapId}`)
    return false
  }
  if (activeLayers.has(basemapId)) {
    return true
  }

  let layer = null
  if (basemapId === 'mapgis') {
    layer = buildMapgisLayer(conf)
  } else if (basemapId === 'gaode-vec' || basemapId === 'gaode-img') {
    layer = buildGaodeLayer(basemapId, conf.zIndex)
  } else {
    const token = await fetchTiandituToken()
    if (!token) {
      console.warn(`无法加载 ${basemapId}（缺少 Key）`)
      return false
    }
    layer = buildTiandituLayer(basemapId, token, conf.zIndex)
  }

  layer.addTo(map)
  activeLayers.set(basemapId, layer)
  updateLabel(map)
  return true
}

/**
 * 移除一层底图（幂等）。
 * @param {string} basemapId 底图标识
 * @returns {boolean} 是否执行过移除
 */
export function removeBasemap(basemapId) {
  const map = getMap()
  const layer = activeLayers.get(basemapId)
  if (!layer) {
    return false
  }
  if (map && map.hasLayer(layer)) {
    map.removeLayer(layer)
  }
  activeLayers.delete(basemapId)
  if (map) {
    updateLabel(map)
  }
  return true
}

/**
 * 切换某层底图的显隐（图层树勾选走这里）。
 *
 * 与旧 setBasemap 的区别：这是"开关一层"，不碰其它层，所以支持影像 + 路网叠加。
 * 关闭最后一层时由 store 侧拦截（FR-M1-05：底图不可全部关闭）。
 *
 * @param {string} basemapId 底图标识
 * @param {boolean} visible 是否显示
 * @returns {Promise<boolean>} 是否成功
 */
export async function toggleBasemap(basemapId, visible) {
  if (visible) {
    const ok = await addBasemap(basemapId)
    if (ok) {
      useMapStore().setBasemap(basemapId)
      eventBus.emit(EVENTS.BASEMAP_CHANGE, { basemap: basemapId, visible: true })
    }
    return ok
  }
  removeBasemap(basemapId)
  useMapStore().setBasemap(basemapId)
  eventBus.emit(EVENTS.BASEMAP_CHANGE, { basemap: basemapId, visible: false })
  return true
}

/**
 * 单选切换底图（保留旧语义，供不需要叠加的场景调用）。
 * @param {'mapgis'|'gaode-vec'|'gaode-img'|'tianditu_vec'|'tianditu_img'} basemap 底图类型
 * @returns {Promise<boolean>} 是否成功
 */
export async function setBasemap(basemap = 'gaode-vec') {
  if (!isMapReady()) {
    console.warn('地图实例未就绪，无法切换底图')
    return false
  }
  const ok = await addBasemap(basemap)
  if (!ok) {
    console.warn(`底图 ${basemap} 加载失败，保持当前底图`)
    return false
  }
  // 其它层全部撤下，保证"单选"语义
  const others = [...activeLayers.keys()].filter((id) => id !== basemap)
  others.forEach((id) => removeBasemap(id))
  useMapStore().setBasemap(basemap)
  eventBus.emit(EVENTS.BASEMAP_CHANGE, { basemap, visible: true })
  return true
}

/**
 * 按图层树当前状态装载底图（建图后调用一次）。
 *
 * 不写死成 setBasemap('mapgis')：默认底图在 config.DEFAULT_BASEMAP_ID 里定义，
 * 改默认只改配置，不碰调用链。
 *
 * @returns {Promise<void>}
 */
export async function initBasemaps() {
  const store = useMapStore()
  const wanted = store.visibleBasemaps
  const list = wanted.length > 0 ? wanted : [store.layers.find((item) => item.group === 'basemap')]
  for (const item of list) {
    if (item.basemapId) {
      // 单层失败不影响其它层（比如天地图缺 Key 时其余照常）
      // eslint-disable-next-line no-await-in-loop
      await addBasemap(item.basemapId)
    }
  }
  if (activeLayers.size === 0) {
    // 兜底：配置的默认底图全挂时退回本地切片，至少不露出灰底
    await addBasemap('mapgis')
  }
}

export default { setBasemap, toggleBasemap, addBasemap, removeBasemap, initBasemaps }
