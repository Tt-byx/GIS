/**
 * 底图图层树状态（FR-M1-05 / FR-M1-06）。
 *
 * 背景：2026-12-03 底图由单条不可关闭的 'basemap' 拆成可叠加的 basemap-* 多条。
 * 拆分带来的两个新约束必须锁住：
 * 1. 允许同时开多层（影像 + 街道图 + 本地切片）；
 * 2. 禁止关到一层不剩（否则露出 Leaflet 容器灰底，看起来像加载失败）。
 */
import { describe, it, expect, beforeEach } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useMapStore } from '../mapStore'
import { BASEMAPS, DEFAULT_BASEMAP_ID } from '@/config'

describe('mapStore 底图组', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('底图条目与 config.BASEMAPS 一一对应', () => {
    const store = useMapStore()
    const basemaps = store.layers.filter((item) => item.group === 'basemap')
    expect(basemaps).toHaveLength(BASEMAPS.length)
    expect(basemaps.map((item) => item.basemapId)).toEqual(BASEMAPS.map((item) => item.id))
  })

  it('默认只开 config.DEFAULT_BASEMAP_ID 那一层', () => {
    const store = useMapStore()
    const visible = store.layers.filter((item) => item.group === 'basemap' && item.visible)
    expect(visible).toHaveLength(1)
    expect(visible[0].basemapId).toBe(DEFAULT_BASEMAP_ID)
  })

  it('可以同时开多层（叠加影像 + 路网）', () => {
    const store = useMapStore()
    store.setLayerVisible('basemap-gaode-img', true)
    store.setLayerVisible('basemap-mapgis', true)
    expect(store.visibleBasemaps).toHaveLength(3)
  })

  it('关最后一层被拒绝（否则露出 Leaflet 容器灰底）', () => {
    const store = useMapStore()
    expect(store.visibleBasemaps).toHaveLength(1)
    store.setLayerVisible('basemap-gaode-vec', false)
    expect(store.visibleBasemaps).toHaveLength(1)
    expect(store.getLayerById('basemap-gaode-vec').visible).toBe(true)
  })

  it('先开一层再关另一层，可以正常换到只剩一层', () => {
    const store = useMapStore()
    store.setLayerVisible('basemap-gaode-img', true)
    store.setLayerVisible('basemap-gaode-vec', false)
    expect(store.visibleBasemaps).toHaveLength(1)
    expect(store.visibleBasemaps[0].basemapId).toBe('gaode-img')
  })

  it('底图不接受透明度（FR-M1-05 规则 3）', () => {
    const store = useMapStore()
    store.setLayerOpacity('basemap-gaode-vec', 0.3)
    expect(store.getLayerById('basemap-gaode-vec').opacity).toBe(1)
  })
})
