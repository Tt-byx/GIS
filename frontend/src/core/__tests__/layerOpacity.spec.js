/**
 * CHK-UNIT · 缺陷 D-1 回归：任意图层都能被设置透明度。
 *
 * 关键场景不是"有 setOpacity 的图层能用"（那条一直好用），而是
 * `L.geoJSON` 的 FeatureGroup——它没有 setOpacity，旧的
 * `else { layer.options.opacity = v }` 只改字段不重绘，导致滑块空转。
 */
import { describe, it, expect, vi } from 'vitest'
import { normalizeOpacity, readLayerOpacity, applyLayerOpacity } from '../layerOpacity'

/** 造一个 Marker 型子图层（Leaflet Marker 有 setOpacity） */
function makeMarker() {
  return { setOpacity: vi.fn(), options: { opacity: 1 } }
}

describe('缺陷 D-1 图层透明度能力降级链', () => {
  it('归一化：夹到 0–1，非数返回 null', () => {
    expect(normalizeOpacity(0.5)).toBe(0.5)
    expect(normalizeOpacity(0)).toBe(0)
    expect(normalizeOpacity(1)).toBe(1)
    expect(normalizeOpacity(1.4)).toBe(1)
    expect(normalizeOpacity(-0.2)).toBe(0)
    expect(normalizeOpacity('0.4')).toBe(0.4)
    expect(normalizeOpacity(Number.NaN)).toBeNull()
    expect(normalizeOpacity(undefined)).toBeNull()
  })

  it('有 setOpacity 的图层：直接调用，options 同步，返回 true', () => {
    const marker = makeMarker()
    expect(applyLayerOpacity(marker, 0.3)).toBe(true)
    expect(marker.setOpacity).toHaveBeenCalledWith(0.3)
    expect(marker.options.opacity).toBe(0.3)
  })

  it('GeoJSON 型图层（FeatureGroup）：逐子图层下发，子 Marker 真的收到透明度', () => {
    const children = [makeMarker(), makeMarker(), makeMarker()]
    const geoJson = {
      options: {},
      eachLayer: (cb) => children.forEach(cb),
    }
    expect(applyLayerOpacity(geoJson, 0.4)).toBe(true)
    for (const child of children) {
      expect(child.setOpacity).toHaveBeenCalledWith(0.4)
      expect(child.options.opacity).toBe(0.4)
    }
  })

  it('面要素子图层没有 setOpacity 时退到 setStyle（描边与填充一起调）', () => {
    const polygon = { setStyle: vi.fn(), options: {} }
    const geoJson = { options: {}, eachLayer: (cb) => cb(polygon) }
    expect(applyLayerOpacity(geoJson, 0.6)).toBe(true)
    expect(polygon.setStyle).toHaveBeenCalledWith({ opacity: 0.6, fillOpacity: 0.6 })
  })

  it('三者都不具备时只同步 options 并返回 false（不假装生效）', () => {
    const plain = { options: {} }
    expect(applyLayerOpacity(plain, 0.5)).toBe(false)
    expect(plain.options.opacity).toBe(0.5)
  })

  it('空图层与非法透明度：不抛错、不改状态', () => {
    expect(applyLayerOpacity(null, 0.5)).toBe(false)
    const marker = makeMarker()
    expect(applyLayerOpacity(marker, Number.NaN)).toBe(false)
    expect(marker.setOpacity).not.toHaveBeenCalled()
  })

  it('读取透明度：无 options.opacity 的图层返回 null（快照据此跳过）', () => {
    expect(readLayerOpacity(makeMarker())).toBe(1)
    expect(readLayerOpacity({ options: {} })).toBeNull()
    expect(readLayerOpacity(undefined)).toBeNull()
  })
})
