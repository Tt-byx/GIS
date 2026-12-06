/**
 * IGServer 服务对象工厂（AR-17：modules 禁止直接 new Zondy.*，必须经本工厂）。
 * 先行实现：URL 拼装与工厂函数；初始化 load 流程由 R3 联调期完善。
 * 地址规则见 03 §11.1；前端禁止出现 IP/端口字面量（A-12 / DEP-09）。
 */
import { IGS_BASE, MAP_DOC_NAME } from '@/config'

/**
 * 取当前页面 origin（含协议/主机/端口）。
 *
 * 为什么必须带 origin：Zondy SDK 的 `queryFeatures` 会用正则校验 URL，
 * 只接受「协议 + host:port + /…/igs/rest/…/FeatureServer」的绝对地址；
 * 传 `/igs/rest/...` 这类相对地址会直接抛「queryFeatures接口不支持传入url取值」，
 * 点选/框选/周边查询全部失效（2026-12-06 验收发现）。
 * 本机开发时 origin 是 http://127.0.0.1:5173，/igs 由 Vite 代理到 6163；
 * 部署后同源由 Nginx 反代，仍然成立。
 * @returns {string} 形如 http://127.0.0.1:5173
 */
function currentOrigin() {
  return typeof window !== 'undefined' && window.location ? window.location.origin : ''
}

/**
 * 拼装要素服务 URL（绝对地址，满足 Zondy SDK 的 URL 校验）。
 * @param {string} [docName] 地图文档名，默认取配置
 * @returns {string} 形如 http://127.0.0.1:5173/igs/rest/services/wh_facility_main/FeatureServer
 */
export function buildFeatureServerUrl(docName = MAP_DOC_NAME) {
  return `${currentOrigin()}${IGS_BASE}/rest/services/${docName}/FeatureServer`
}

/**
 * 拼装地图文档服务 URL（绝对地址，原因同上）。
 * @param {string} [docName] 地图文档名，默认取配置
 * @returns {string} 形如 http://127.0.0.1:5173/igs/rest/services/wh_facility_main/MapServer
 */
export function buildMapServerUrl(docName = MAP_DOC_NAME) {
  return `${currentOrigin()}${IGS_BASE}/rest/services/${docName}/MapServer`
}

/**
 * 创建要素服务图层对象（空间/属性查询均经此对象，03 §11.3）。
 * @param {string} [docName] 地图文档名
 * @returns {object} zondy.layer.IGSFeatureLayer 实例
 */
export function createFeatureLayer(docName = MAP_DOC_NAME) {
  return new zondy.layer.IGSFeatureLayer({ url: buildFeatureServerUrl(docName) })
}

/**
 * 创建要素服务对象（03 §11.3：点选/画框/周边查询由浏览器直接调要素服务，A-20）。
 * AR-17：modules 禁止 new Zondy.*，FeatureServer 的构造收敛于本工厂。
 * @param {string} [docName] 地图文档名
 * @returns {object} zondy.service.FeatureServer 实例
 */
export function createFeatureServer(docName = MAP_DOC_NAME) {
  return new zondy.service.FeatureServer({ url: buildFeatureServerUrl(docName) })
}

/**
 * 构造查询几何 Polygon（AR-17：Zondy 类的构造收敛于 core）。
 * 坐标为 GeoJSON 环数组 [[[lon, lat], ...], ...]。
 * @param {Array<Array<Array<number>>>} rings GeoJSON 多边形环
 * @returns {object} zondy.geometry.Polygon 实例
 */
export function createQueryPolygon(rings) {
  return new zondy.geometry.Polygon({ coordinates: rings })
}

/**
 * 构造查询几何 Point。
 * @param {Array<number>} coords [lon, lat]
 * @returns {object} zondy.geometry.Point 实例
 */
export function createQueryPoint(coords) {
  return new zondy.geometry.Point({ coordinates: coords })
}

/**
 * 创建 Leaflet 版瓦片底图图层对象。
 * @param {string} tileServiceUrl 瓦片服务完整路径（由 R3 从配置传入）
 * @returns {object} zondy.leaflet.layer.IGSTileLayer 实例
 */
export function createTileLayer(tileServiceUrl) {
  return new zondy.leaflet.layer.IGSTileLayer(tileServiceUrl)
}
