/**
 * 底图纠偏的**生效性**回归（2026-12-03）。
 *
 * 上一版把纠偏写在 `getTileUrl` 里（换瓦片编号），数学上只能纠正整数瓦片距离，
 * 588m 的偏移在 z13 只有 36px —— 编号根本不会变，用户看到的就是"没纠偏 / 不贴合"。
 * 这组用例用**真实的 Leaflet 对象**跑子类的两个钩子，锁死：
 *   1) 瓦片被摆到"未纠偏位置 + 纠偏位移"，而不是原位置或整瓦片跳格；
 *   2) 位移方向为西、北（GCJ 相对 WGS 东偏南，影像要往反方向搬）；
 *   3) 可视范围向取图侧扩展，避免视口边缘露灰底。
 */
import { describe, it, expect, beforeAll } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

const LEAFLET_DIST = path.resolve(process.cwd(), 'public/libs/leaflet/leaflet.js')
const CENTER = { lng: 114.32, lat: 30.52 }

let L
let GcjTileLayer

beforeAll(async () => {
  // 项目的 Leaflet 走 <script> 全局引入（AR-19），测试里同样塞到 globalThis。
  // 用间接 eval 让 UMD 在全局作用域执行，直接挂出 window.L
  globalThis.eval(fs.readFileSync(LEAFLET_DIST, 'utf8'))
  L = globalThis.L
  const { createGcjTileLayerClass } = await import('../basemap')
  GcjTileLayer = createGcjTileLayerClass()
  expect(GcjTileLayer).toBeTruthy()
})

/**
 * 造一个够用的假 map（只喂子类钩子需要的接口）。
 * @param {number} zoom 瓦片层级
 * @returns {object} 假 map
 */
function fakeMap(zoom = 16) {
  return {
    getCenter: () => L.latLng(CENTER.lat, CENTER.lng),
    getZoom: () => zoom,
    project: (latlng, z) => L.CRS.EPSG3857.latLngToPoint(latlng, z),
    getZoomScale: (to, from) => Math.pow(2, from - to),
    getSize: () => L.point(1200, 800),
    _animatingZoom: false,
  }
}

/**
 * 造一个挂好假 map 的图层。
 * @param {number} zoom 瓦片层级
 * @returns {object} 图层实例
 */
function makeLayer(zoom = 16) {
  const layer = new GcjTileLayer('https://example.com/{z}/{x}/{y}.png', {
    subdomains: ['1'],
    minZoom: 8,
    maxZoom: 18,
  })
  layer._map = fakeMap(zoom)
  layer._tileZoom = zoom
  layer._level = { origin: L.point(0, 0) }
  return layer
}

describe('高德底图纠偏（像素平移）', () => {
  it('瓦片位置 = 未纠偏位置 + 纠偏位移，方向为西/北', () => {
    const zoom = 16
    const layer = makeLayer(zoom)
    const coords = L.point(1000, 2000)
    coords.z = zoom
    const pos = layer._getTilePos(coords)
    const base = L.point(coords.x * 256, coords.y * 256)
    const dx = pos.x - base.x
    const dy = pos.y - base.y

    // z16 武汉：GCJ 相对 WGS 东 608m、南 311m（墨卡托），影像反过来往西/北挪
    expect(dx).toBeLessThan(-230)
    expect(dx).toBeGreaterThan(-280)
    expect(dy).toBeLessThan(-110)
    expect(dy).toBeGreaterThan(-150)
  })

  it('位移随层级等比放大（z14 约为 z16 的 1/4）', () => {
    const shiftAt = (zoom) => {
      const layer = makeLayer(zoom)
      const coords = L.point(0, 0)
      coords.z = zoom
      return -layer._getTilePos(coords).x
    }
    const s16 = shiftAt(16)
    const s14 = shiftAt(14)
    expect(s14 / s16).toBeGreaterThan(0.2)
    expect(s14 / s16).toBeLessThan(0.3)
  })

  it('取图范围整体跟位移平移，视口边缘不留灰底', () => {
    const layer = makeLayer(16)
    const center = L.latLng(CENTER.lat, CENTER.lng)
    const bounds = layer._getTiledPixelBounds(center)
    const shift = layer._gcjShift()
    const half = L.point(1200, 800).divideBy(2)
    const plain = L.CRS.EPSG3857.latLngToPoint(center, 16).floor().subtract(half)

    // 内容往西/北搬 → 需要更多东/南侧（max 侧）的瓦片补满视口
    expect(bounds.max.x).toBeGreaterThanOrEqual(plain.x + 2 * half.x - shift.x)
    expect(bounds.max.y).toBeGreaterThanOrEqual(plain.y + 2 * half.y - shift.y)
    // 西/北侧不再需要那么多，但也不能少到露底：至少留一格缓冲
    expect(bounds.min.x).toBeLessThanOrEqual(plain.x - shift.x + 256)
  })
})
