/**
 * 高德底图坐标纠偏（2026-12-03 修正）回归。
 *
 * 背景：高德瓦片是 GCJ-02，项目数据是 EPSG:4490，武汉中心实测相差 588m
 * （东 524m、南 268m）。初版用"换瓦片编号"纠偏，只能纠正整数瓦片距离，
 * z13 时偏移仅 36px、编号不变 → 等于完全没纠，用户看到的就是"不贴合"。
 * 这里锁死偏算算法本身的方向和量级，防止再次写反符号或退回编号置换。
 */
import { describe, it, expect } from 'vitest'
import { wgs84ToGcj02 } from '../basemap'

/** 武汉三区中心（DEFAULT_CENTER） */
const WGS = [114.32, 30.52]

/**
 * 经纬度差值换算成地面米（小范围平面近似足够）。
 * @param {number} dLng 经度差（度）
 * @param {number} lat 参考纬度
 * @param {number} dLat 纬度差（度）
 * @returns {number} 距离（米）
 */
function toMeters(dLng, lat, dLat) {
  const mPerDegLat = 111320
  const mPerDegLng = 111320 * Math.cos((lat * Math.PI) / 180)
  return Math.hypot(dLng * mPerDegLng, dLat * mPerDegLat)
}

describe('GCJ-02 纠偏量（WGS84 → GCJ-02）', () => {
  it('武汉中心偏移方向为东偏南，量级 500~650m', () => {
    const [gcjLng, gcjLat] = wgs84ToGcj02(WGS[0], WGS[1])
    expect(gcjLng).toBeGreaterThan(WGS[0]) // 东移
    expect(gcjLat).toBeLessThan(WGS[1]) // 南移
    const dist = toMeters(gcjLng - WGS[0], WGS[1], gcjLat - WGS[1])
    expect(dist).toBeGreaterThan(500)
    expect(dist).toBeLessThan(650)
  })

  it('境外不做偏移（如东京）', () => {
    expect(wgs84ToGcj02(139.69, 35.68)).toEqual([139.69, 35.68])
  })

  it('偏移量在本市范围内近似常量（中心算一次即可，残差 < 30m）', () => {
    const [lng0, lat0] = WGS
    const [gl, ga] = wgs84ToGcj02(lng0, lat0)
    const d0 = [gl - lng0, ga - lat0]
    // 研究区西南角，约 20km 外
    const [gl2, ga2] = wgs84ToGcj02(lng0 - 0.2, lat0 - 0.15)
    const d1 = [gl2 - (lng0 - 0.2), ga2 - (lat0 - 0.15)]
    const residual = toMeters(d1[0] - d0[0], lat0, d1[1] - d0[1])
    expect(residual).toBeLessThan(30)
  })
})
