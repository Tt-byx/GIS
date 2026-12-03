/**
 * CHK-UNIT · T-042 图层控制（FR-M1-05 处理规则 3/5）+ 缺陷 D-1 回归。
 *
 * 图层树上的"透明度"滑块链路是：LayerTree emit → App.vue → layerControl.changeOpacity
 * → store 落状态 → 底层图层重绘。断在最后一环时界面看着"数值在动"，地图毫无反应，
 * 所以这里断言的是底层子图层（Marker）真的收到了 setOpacity。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const { getMapMock } = vi.hoisted(() => ({ getMapMock: vi.fn() }))

vi.mock('@/core/mapInstance', () => ({
  getMap: getMapMock,
  setMap: vi.fn(),
  isMapReady: vi.fn(() => true),
}))

import { changeOpacity, toggleLayer, applyLayerState } from '../layerControl'
import { registerLayer, removeFromMap } from '@/core/layerRegistry'
import { useMapStore } from '@/stores/mapStore'

const FACILITY_ID = 'facility-edu'

/** 造一个 GeoJSON 型设施图层：自身无 setOpacity，子层是 Marker */
function makeGeoJsonLayer(count = 2) {
  const children = Array.from({ length: count }, () => ({ setOpacity: vi.fn(), options: { opacity: 1 } }))
  return {
    options: {},
    eachLayer: (cb) => children.forEach(cb),
    children,
  }
}

describe('T-042 图层控制（透明度 / 显隐 / 状态回放）', () => {
  let fakeMap
  let store

  beforeEach(() => {
    setActivePinia(createPinia())
    store = useMapStore()
    fakeMap = {
      addLayer: vi.fn(),
      removeLayer: vi.fn(),
      hasLayer: vi.fn(() => true),
    }
    getMapMock.mockReturnValue(fakeMap)
  })

  afterEach(() => {
    removeFromMap(FACILITY_ID)
    vi.restoreAllMocks()
  })

  it('D-1：GeoJSON 设施图层调透明度时，红色设施点（Marker）真的变透明', () => {
    const layer = makeGeoJsonLayer(3)
    registerLayer(FACILITY_ID, layer)

    changeOpacity(FACILITY_ID, 0.4)

    for (const child of layer.children) {
      expect(child.setOpacity).toHaveBeenCalledWith(0.4)
    }
    expect(store.getLayerById(FACILITY_ID).opacity).toBe(0.4)
  })

  it('透明度越界时按 0–1 夹取后再下发（滑块理论上不会越界，防的是代码直调）', () => {
    const layer = makeGeoJsonLayer(1)
    registerLayer(FACILITY_ID, layer)

    changeOpacity(FACILITY_ID, 1.8)

    expect(layer.children[0].setOpacity).toHaveBeenCalledWith(1)
    expect(store.getLayerById(FACILITY_ID).opacity).toBe(1)
  })

  it('底图不接受透明度（FR-M1-05 规则 3：底图不可调）', () => {
    // 2026-12-03：底图由单条 'basemap' 拆成多选叠加的 basemap-* 条目
    changeOpacity('basemap-gaode-vec', 0.2)
    expect(store.getLayerById('basemap-gaode-vec').opacity).toBe(1)
  })

  it('后登记的图层能被 applyLayerState 回放到 store 状态（D-3 装配顺序 + D-1 联动）', () => {
    store.setLayerVisible(FACILITY_ID, false)
    store.setLayerOpacity(FACILITY_ID, 0.6)
    const layer = makeGeoJsonLayer(2)
    registerLayer(FACILITY_ID, layer)

    applyLayerState()

    // 显隐：store 说不可见 → 从地图移除
    expect(fakeMap.removeLayer).toHaveBeenCalledWith(layer)
    // 透明度：不只是写 store，子图层同样收到
    expect(layer.children[0].setOpacity).toHaveBeenCalledWith(0.6)
    expect(layer.children[1].setOpacity).toHaveBeenCalledWith(0.6)
  })

  it('显隐切换：可见时补 addLayer，不可见时 removeLayer（规则 5）', () => {
    const layer = makeGeoJsonLayer(1)
    registerLayer(FACILITY_ID, layer)
    fakeMap.hasLayer.mockReturnValue(false)

    toggleLayer(FACILITY_ID, true)
    expect(fakeMap.addLayer).toHaveBeenCalledWith(layer)
    expect(store.getLayerById(FACILITY_ID).visible).toBe(true)

    fakeMap.hasLayer.mockReturnValue(true)
    toggleLayer(FACILITY_ID, false)
    expect(fakeMap.removeLayer).toHaveBeenCalledWith(layer)
    expect(store.getLayerById(FACILITY_ID).visible).toBe(false)
  })
})
