/**
 * CHK-UNIT · T-040 DoD 2：坐标格式化与 WKT 转换（FR-M1-03/04）。
 * 距/面积用球面量算，禁平面近似——这里用"度数→米"的已知量级做夹逼，
 * 避免把错误的平面欧氏实现也判成通过。
 */
import { describe, it, expect } from 'vitest'
import {
  isValidLonLat,
  formatCoordinate,
  measureLength,
  measureArea,
  parseWktPoint,
  toWktPoint,
  toTurfPoint,
} from '../geoUtil'

describe('T-040 geoUtil 坐标与几何工具', () => {
  it('经纬度合法性：区间内为 true，越界/非数为 false', () => {
    expect(isValidLonLat(114.32, 30.52)).toBe(true)
    expect(isValidLonLat(-180, -90)).toBe(true)
    expect(isValidLonLat(180, 90)).toBe(true)
    expect(isValidLonLat(181, 30)).toBe(false)
    expect(isValidLonLat(114, -91)).toBe(false)
    expect(isValidLonLat(Number.NaN, 30)).toBe(false)
    expect(isValidLonLat('114', 30)).toBe(false)
  })

  it('坐标格式化固定 6 位小数，非法值给占位符（FR-M1-03 规则 2）', () => {
    expect(formatCoordinate(114.3)).toBe('114.300000')
    expect(formatCoordinate(30.123456789)).toBe('30.123457')
    expect(formatCoordinate(Number.NaN)).toBe('—')
    expect(formatCoordinate(undefined)).toBe('—')
  })

  it('POINT WKT 解析：大小写与空白宽容，非 POINT/越界返回 null', () => {
    expect(parseWktPoint('POINT(114.32 30.52)')).toEqual([114.32, 30.52])
    expect(parseWktPoint('point ( 114.32  30.52 )')).toEqual([114.32, 30.52])
    expect(parseWktPoint('POINT(-114.32 -30.52)')).toEqual([-114.32, -30.52])
    expect(parseWktPoint('LINESTRING(114.3 30.5, 114.4 30.6)')).toBeNull()
    expect(parseWktPoint('POINT(200 30)')).toBeNull()
    expect(parseWktPoint(null)).toBeNull()
  })

  it('经纬度转 WKT：非法坐标返回 null（不产出残缺 WKT）', () => {
    expect(toWktPoint(114.32, 30.52)).toBe('POINT(114.32 30.52)')
    expect(toWktPoint(200, 30)).toBeNull()
    expect(toWktPoint(114.32, Number.NaN)).toBeNull()
  })

  it('toTurfPoint 产出标准 Point Feature，非法坐标返回 null', () => {
    expect(toTurfPoint(114.3, 30.5)).toEqual({
      type: 'Feature',
      properties: {},
      geometry: { type: 'Point', coordinates: [114.3, 30.5] },
    })
    expect(toTurfPoint(114.3, 91)).toBeNull()
  })

  it('球面长度：纬度差 0.001° ≈ 111 m（平面近似与球面量算在本量级一致，允许 15% 容差）', () => {
    const meters = measureLength([
      [114.3, 30.5],
      [114.3, 30.501],
    ])
    expect(meters).toBeGreaterThan(95)
    expect(meters).toBeLessThan(128)
    // 点数不足直接 0，不抛错（测量工具的防御口径）
    expect(measureLength([[114.3, 30.5]])).toBe(0)
    expect(measureLength(null)).toBe(0)
  })

  it('折线长度逐段累加：两段各 0.001° 应约等于单段的两倍（turf length 而非 distance）', () => {
    const one = measureLength([
      [114.3, 30.5],
      [114.3, 30.501],
    ])
    const two = measureLength([
      [114.3, 30.5],
      [114.3, 30.501],
      [114.3, 30.502],
    ])
    expect(two).toBeCloseTo(one * 2, 0)
  })

  it('球面面积：0.001° × 0.001° 在 30.5°N ≈ 1 万 m² 量级，且自动闭合环', () => {
    const open = measureArea([
      [114.3, 30.5],
      [114.301, 30.5],
      [114.301, 30.501],
      [114.3, 30.501],
    ])
    const closed = measureArea([
      [114.3, 30.5],
      [114.301, 30.5],
      [114.301, 30.501],
      [114.3, 30.501],
      [114.3, 30.5],
    ])
    expect(open).toBeGreaterThan(9000)
    expect(open).toBeLessThan(13000)
    expect(open).toBeCloseTo(closed, 3)
    expect(measureArea([[114.3, 30.5], [114.301, 30.5]])).toBe(0)
  })
})
