/**
 * 设施点数据层测试（R4 集成件）：分页聚合、五层注册、分类计数、缓存语义。
 *
 * 2026-12-04 起数据源只剩 API-02（zondy 要素服务那条路径传 FeatureServer 地址必失败，
 * 已删除），因此这里不再有要素服务桩，统一 mock `@/api/facility`。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'

const { getMapMock, fetchFacilitiesMock } = vi.hoisted(() => ({
  getMapMock: vi.fn(),
  fetchFacilitiesMock: vi.fn(),
}))

vi.mock('@/core/mapInstance', () => ({
  getMap: getMapMock,
  setMap: vi.fn(),
  isMapReady: vi.fn(() => true),
}))

vi.mock('@/api/facility', () => ({
  fetchFacilities: fetchFacilitiesMock,
}))

import {
  fetchAllFacilities,
  buildFacilityLayers,
  loadFacilityLayers,
  getCachedFacilities,
  clearFacilityLayers,
  FACILITY_LAYER_IDS,
} from '../index'
import { hasLayer } from '@/core/layerRegistry'
import { removeFromMap } from '@/core/layerRegistry'

/**
 * 造 N 条契约结构的设施（02 §6.2）。
 * @param {number} count 条数
 * @param {string} categoryL1 大类
 * @param {number} [offset] 编码起始序号
 * @returns {Array<object>} 设施列表
 */
function makeList(count, categoryL1 = 'EDU', offset = 0) {
  return Array.from({ length: count }, (_, i) => ({
    facCode: `${categoryL1}-${offset + i}`,
    name: `设施-${categoryL1}-${offset + i}`,
    categoryL1,
    lon: 114.3 + (offset + i) * 0.001,
    lat: 30.5 + (offset + i) * 0.001,
  }))
}

/**
 * 按页码返回分片，模拟后端分页。
 * @param {Array<object>} all 全量数据
 * @returns {Function} fetchFacilities 的假实现
 */
function paged(all) {
  return vi.fn(({ page, size }) => {
    const start = (page - 1) * size
    return Promise.resolve({ total: all.length, list: all.slice(start, start + size) })
  })
}

describe('设施点数据层（R4 集成件）', () => {
  beforeEach(() => {
    globalThis.L = {
      geoJSON: vi.fn(() => ({ addTo: vi.fn() })),
      marker: vi.fn(() => ({ addTo: vi.fn(), on: vi.fn() })),
      divIcon: vi.fn((opts) => opts),
    }
    getMapMock.mockReturnValue({ addLayer: vi.fn(), removeLayer: vi.fn(), hasLayer: vi.fn(() => true) })
    fetchFacilitiesMock.mockReset()
    for (const id of FACILITY_LAYER_IDS) {
      removeFromMap(id)
    }
  })

  afterEach(() => {
    clearFacilityLayers()
    vi.restoreAllMocks()
    vi.useRealTimers()
  })

  it('fetchAllFacilities 过滤无坐标点', async () => {
    fetchFacilitiesMock.mockResolvedValue({
      total: 2,
      list: [makeList(1)[0], { facCode: 'B', name: 'b', categoryL1: 'EDU' }], // B 无坐标应被过滤
    })
    const list = await fetchAllFacilities()
    expect(list).toHaveLength(1)
    expect(list[0].facCode).toBe('EDU-0')
  })

  it('fetchAllFacilities 按 200/页把全量拉完（450 条 → 3 页）', async () => {
    const all = makeList(450)
    fetchFacilitiesMock.mockImplementation(paged(all))

    const list = await fetchAllFacilities()

    expect(list).toHaveLength(450)
    const pages = fetchFacilitiesMock.mock.calls.map(([q]) => q.page).sort((a, b) => a - b)
    expect(pages).toEqual([1, 2, 3])
    // 每页都不许超过契约上限
    expect(fetchFacilitiesMock.mock.calls.every(([q]) => q.size === 200)).toBe(true)
    // 不重不漏
    expect(new Set(list.map((it) => it.facCode)).size).toBe(450)
  })

  it('单页重试后成功不丢数据', async () => {
    vi.useFakeTimers()
    const all = makeList(450)
    const ok = paged(all)
    let failedOnce = false
    fetchFacilitiesMock.mockImplementation((q) => {
      if (q.page === 2 && !failedOnce) {
        failedOnce = true
        return Promise.reject(new Error('timeout of 30000ms exceeded'))
      }
      return ok(q)
    })

    const pending = fetchAllFacilities()
    await vi.advanceTimersByTimeAsync(2000)
    const list = await pending

    expect(list).toHaveLength(450)
  })

  it('单页彻底失败只告警，不拖垮整层', async () => {
    vi.useFakeTimers()
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const all = makeList(450)
    const ok = paged(all)
    fetchFacilitiesMock.mockImplementation((q) => (q.page === 2
      ? Promise.reject(new Error('timeout of 30000ms exceeded'))
      : ok(q)))

    const pending = fetchAllFacilities()
    await vi.advanceTimersByTimeAsync(5000)
    const list = await pending

    expect(list).toHaveLength(250) // 第 1 页 200 条 + 第 3 页 50 条
    expect(warn.mock.calls.some(([msg]) => String(msg).includes('第 2 页'))).toBe(true)
  })

  it('buildFacilityLayers 按五类建层并注册到约定 id（facility-edu 等）', () => {
    const facilities = [
      { facCode: 'E1', categoryL1: 'EDU', lon: 114.3, lat: 30.5 },
      { facCode: 'E2', categoryL1: 'EDU', lon: 114.31, lat: 30.51 },
      { facCode: 'M1', categoryL1: 'MED', lon: 114.32, lat: 30.52 },
    ]
    const { layers, counts } = buildFacilityLayers(facilities)

    expect(Object.keys(layers).sort()).toEqual([...FACILITY_LAYER_IDS].sort())
    expect(FACILITY_LAYER_IDS).toContain('facility-edu')
    expect(counts).toEqual({ EDU: 2, MED: 1, CUL: 0, WEL: 0, COM: 0 })
    for (const id of FACILITY_LAYER_IDS) {
      expect(hasLayer(id)).toBe(true)
    }
  })

  it('loadFacilityLayers 缓存全量设施，getCachedFacilities 命中；clearFacilityLayers 清层清缓存', async () => {
    fetchFacilitiesMock.mockResolvedValue({
      total: 6,
      list: [
        ...makeList(2, 'EDU'),
        ...makeList(1, 'MED', 2),
        ...makeList(1, 'CUL', 3),
        ...makeList(1, 'WEL', 4),
        ...makeList(1, 'COM', 5),
      ],
    })

    const { counts } = await loadFacilityLayers()
    expect(counts.EDU).toBe(2)
    expect(getCachedFacilities()).toHaveLength(6)

    clearFacilityLayers()
    expect(getCachedFacilities()).toBeNull()
    for (const id of FACILITY_LAYER_IDS) {
      expect(hasLayer(id)).toBe(false)
    }
  })

  it('重复 loadFacilityLayers 幂等（先移除旧层再重建）', async () => {
    fetchFacilitiesMock.mockResolvedValue({
      total: 5,
      list: [
        ...makeList(1, 'EDU'),
        ...makeList(1, 'MED', 1),
        ...makeList(1, 'CUL', 2),
        ...makeList(1, 'WEL', 3),
        ...makeList(1, 'COM', 4),
      ],
    })

    const fakeMap = { removeLayer: vi.fn() }
    getMapMock.mockReturnValue(fakeMap)
    await loadFacilityLayers()
    fakeMap.removeLayer.mockClear()
    await loadFacilityLayers()
    // 重建前先移除 5 个旧层
    expect(fakeMap.removeLayer).toHaveBeenCalledTimes(5)
  })
})
