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
 * 本机开发时 origin 为当前访问源，/igs 由 Vite 代理到服务端；
 * 部署后同源由 Nginx 反代，仍然成立。
 * @returns {string} 形如 https://<host>
 */
function currentOrigin() {
  return typeof window !== 'undefined' && window.location ? window.location.origin : ''
}

/**
 * 拼装要素服务 URL（绝对地址，满足 Zondy SDK 的 URL 校验）。
 * @param {string} [docName] 地图文档名，默认取配置
 * @returns {string} 形如 <origin>/igs/rest/services/wh_facility_main/FeatureServer
 */
export function buildFeatureServerUrl(docName = MAP_DOC_NAME) {
  return `${currentOrigin()}${IGS_BASE}/rest/services/${docName}/FeatureServer`
}

/**
 * 拼装地图文档服务 URL（绝对地址，原因同上）。
 * @param {string} [docName] 地图文档名，默认取配置
 * @returns {string} 形如 <origin>/igs/rest/services/wh_facility_main/MapServer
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

/** 要素查询服务工厂：空间查询降级缓存（where → 已归一化要素列表），避免 IGServer 不支持 geometry 参数时每次重复拉取全表 */
const spatialFallbackCache = new Map()

/**
 * 创建要素查询服务对象（03 §11.3：点选/画框/周边查询由浏览器直接调要素服务，A-20）。
 * 经同源 /igs 反代调用 IGServer MapServer/{layerId}/query（避免 Zondy FeatureServer
 * 拒绝相对路径且限制单字段 outFields 返回 400 的已知缺陷），输出统一归一化为 GeoJSON 要素。
 * @param {string} [docName] 地图文档名
 * @returns {{queryFeatures: (opts: object) => Promise<object>}} 要素查询服务实例
 */
export function createFeatureServer(docName = MAP_DOC_NAME) {
  const mapUrl = buildMapServerUrl(docName)
  return {
    async queryFeatures({
      layerId = '0',
      geometry,
      spatialRel = 'INTERSECTS',
      returnGeometry = true,
      outSrs = 'EPSG:4490',
      resultRecordCount = 6000,
      where,
    } = {}) {
      const normalizedWhere = where || '1=1'
      const baseParams = {
        where: normalizedWhere,
        outFields: '*',
        returnGeometry: String(Boolean(returnGeometry)),
        outSrs,
        resultRecordCount: String(resultRecordCount),
        f: 'json',
      }
      const queryUrl = `${mapUrl}/${layerId}/query`
      const runQuery = async (extraParams) => {
        const params = new URLSearchParams({ ...baseParams, ...extraParams })
        const resp = await fetch(`${queryUrl}?${params.toString()}`, {
          headers: { Accept: 'application/json' },
        })
        if (!resp.ok) {
          throw new Error(`要素服务查询失败（HTTP ${resp.status}）`)
        }
        return resp.json()
      }

      let data = null
      if (geometry && Array.isArray(geometry.coordinates)) {
        const arcGisRel =
          spatialRel === 'CONTAINS' ? 'esriSpatialRelContains' : 'esriSpatialRelIntersects'
        data = await runQuery({
          geometry: JSON.stringify({
            rings: geometry.coordinates,
            spatialReference: { wkid: 4490 },
          }),
          geometryType: 'esriGeometryPolygon',
          spatialRel: arcGisRel,
          inSR: '4490',
        })
        // IGServer 10.7 部分地图服务对 geometry 参数返回空对象 {} 或 error，此时退回按 where 拉取后由前端精确相交过滤
        if (!data || data.error || !Array.isArray(data.features)) {
          data = null
        }
      }

      const cacheKey = `${docName}/${layerId}|${normalizedWhere}`
      if (!data) {
        if (spatialFallbackCache.has(cacheKey)) {
          return { data: { featureSet: { features: spatialFallbackCache.get(cacheKey) } } }
        }
        data = await runQuery({ resultRecordCount: '6000' })
      }
      if (data && data.error) {
        throw new Error(data.error.message || '要素服务查询失败')
      }
      const rawFeatures = Array.isArray(data?.features) ? data.features : []
      const features = rawFeatures
        .map((item) => {
          const attrs = item.attributes || item.properties || {}
          const geom = item.geometry || {}
          const lon = Number(geom.x ?? geom.coordinates?.[0] ?? attrs.LON)
          const lat = Number(geom.y ?? geom.coordinates?.[1] ?? attrs.LAT)
          if (!Number.isFinite(lon) || !Number.isFinite(lat)) {
            return null
          }
          return {
            type: 'Feature',
            attributes: attrs,
            properties: attrs,
            geometry: { type: 'Point', coordinates: [lon, lat] },
          }
        })
        .filter(Boolean)

      if (geometry && Array.isArray(geometry.coordinates) && !spatialFallbackCache.has(cacheKey) && features.length > 0) {
        spatialFallbackCache.set(cacheKey, features)
      }
      return { data: { featureSet: { features } } }
    },
  }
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
