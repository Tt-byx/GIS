/**
 * 前端唯一配置源（AR-26：12 个键必须全部存在，业务代码禁止出现字面量）。
 * 修改本文件 = 修改配置，禁止把配置散落到任何业务模块（P-06/X-10）。
 */

/** IGServer 反代前缀（A-12：禁止直连 6163） */
export const IGS_BASE = '/igs'

/** 业务接口前缀 */
export const API_BASE = '/api/v1'

/** IGServer 地图文档服务名（2026-11-30 更正为实际发布名，见 docs/服务发布清单.md §2.1） */
export const MAP_DOC_NAME = 'wh_facility_main'

/** IGServer 瓦片服务名（§2.3） */
export const TILE_SERVICE_NAME = 'wh_facility_tile'

/**
 * 底图清单（FR-M1-06）。id 与 map-base/basemap.js 的分支一一对应，新增底图两处同步改。
 *
 * 为什么加高德：IGServer 本地切片 `wh_facility_tile` 只切了路网和设施符号，
 * 没有底色、地名、水系，看起来就是一片灰（2026-12-03 用户反馈"底图呢"直接原因是这个）。
 *
 * zIndex 决定叠加时的层次：影像打底、矢量街道图在其上、本地切片最上（只画路网，压住彩色设施符号）。
 * 三者都是 tileLayer，同处 Leaflet 的 tilePane（z-index 200），永远在设施点（overlayPane 400）之下。
 *
 * blend：本地切片的 PNG 带**不透明白底**，直接叠在高德上会把街道图盖掉（实测只剩边缘露出）。
 * 用 multiply（正片叠底）让白底自然消失：白 × 底 = 底，黑路网 × 底 = 黑，正好当一层路网注记。
 */
export const BASEMAPS = [
  { id: 'tianditu_img', name: '天地图影像', zIndex: 0 },
  { id: 'gaode-img', name: '高德卫星影像', zIndex: 1 },
  { id: 'tianditu_vec', name: '天地图矢量', zIndex: 2 },
  { id: 'gaode-vec', name: '高德街道图', zIndex: 3 },
  { id: 'mapgis', name: 'MapGIS 本地切片', zIndex: 4, blend: 'multiply' },
]

/** 默认开启的底图 id（打开页面即可见，其余按需在图层树勾选） */
export const DEFAULT_BASEMAP_ID = 'gaode-vec'

/** 图层索引（03 §11.2，A-11：必须与 IGServer 发布结果一致） */
export const LAYERS = {
  LAYER_FACILITY: 'wh_facility_main/0',
  LAYER_DISTRICT: 'wh_facility_main/1',
  LAYER_STREET: 'wh_facility_main/2',
  LAYER_RESIDENTIAL: 'wh_facility_main/3',
}

/** 请求超时（毫秒，03 §2.1） */
export const TIMEOUT = {
  default: 30000,
  analysis: 60000,
}

export const MIN_ZOOM = 8

export const MAX_ZOOM = 18

/** 初始中心（武汉三区概略中心，CGCS2000 与 WGS84 厘米级一致） */
export const DEFAULT_CENTER = [114.32, 30.52]

export const DEFAULT_ZOOM = 11

/** 聚合/散开分界（FR-M3-04：zoom<14 聚合，>=14 散开） */
export const CLUSTER_ZOOM_THRESHOLD = 14

/** 标注显示分界（FR-M3-07） */
export const LABEL_ZOOM_THRESHOLD = 14

/** 名称联想防抖（FR-M2-05：300ms） */
export const SUGGEST_DEBOUNCE_MS = 300
