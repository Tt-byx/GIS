/**
 * 设施点数据层测试（R4 集成件）：五层注册、分类计数、缓存语义。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'

const { getMapMock, createFeatureServerMock } = vi.hoisted(() => ({
  getMapMock: vi.fn(),
  createFeatureServerMock: vi.fn(),
}))

vi.mock('@/core/mapInstance', () => ({
  getMap: getMapMock,
  setMap: vi.fn(),
  isMapReady: vi.fn(() => true),
}))

const { fetchFacilitiesMock } = vi.hoisted(() => ({
  fetchFacilitiesMock: vi.fn(),
}))

vi.mock('@/api/facility', () => ({
  fetchFacilities: fetchFacilitiesMock,
}))

vi.mock('@/core/serviceFactory', () => ({
  createFeatureServer: createFeatureServerMock,
  createQueryPolygon: vi.fn(),
  createQueryPoint: vi.fn(),
  buildFeatureServerUrl: vi.fn(() => '/igs/rest/services/Map/wh_facility/FeatureServer'),
  buildMapServerUrl: vi.fn(),
  createFeatureLayer: vi.fn(),
  createTileLayer: vi.fn(),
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

/** 造一个五类各 N 条的要素服务响应（GDB 原始字段） */
function makeServerFeatures(perCategory) {
  const codes = ['EDU', 'MED', 'CUL', 'WEL', 'COM']
  const features = []
  codes.forEach((code) => {
    for (let i = 0; i < perCategory[code]; i += 1) {
      features.push({
        attributes: {
          FAC_CODE: `${code}-${i}`,
          NAME: `设施-${code}-${i}`,
          CAT_L1: code,
          LON: 114 + i * 0.001,
          LAT: 30.5 + i * 0.001,
        },
        geometry: { type: 'Point', coordinates: [114 + i * 0.001, 30.5 + i * 0.001] },
      })
    }
  })
  return features
}

describe('设施点数据层（R4 集成件）', () => {
  beforeEach(() => {
    globalThis.L = {
      geoJSON: vi.fn(() => ({ addTo: vi.fn() })),
      marker: vi.fn(() => ({ addTo: vi.fn(), on: vi.fn() })),
      divIcon: vi.fn((opts) => opts),
    }
    getMapMock.mockReturnValue({ addLayer: vi.fn(), removeLayer: vi.fn(), hasLayer: vi.fn(() => true) })
    createFeatureServerMock.mockReset()
    fetchFacilitiesMock.mockReset()
    for (const id of FACILITY_LAYER_IDS) {
      removeFromMap(id)
    }
  })

  afterEach(() => {
    clearFacilityLayers()
    vi.restoreAllMocks()
  })

  it('fetchAllFacilities 映射为契约结构且过滤无坐标点', async () => {
    createFeatureServerMock.mockReturnValue({
      // 实现用的是回调式 queryFeatures(param, onSuccess, onError)，返回 Promise 不会被消费
      queryFeatures: vi.fn((params, onSuccess) =>
        onSuccess({
          data: {
            featureSet: {
              features: [
                { attributes: { FAC_CODE: 'A', NAME: 'a', CAT_L1: 'EDU', LON: 114, LAT: 30.5 }, geometry: { type: 'Point', coordinates: [114, 30.5] } },
                { attributes: { FAC_CODE: 'B', NAME: 'b', CAT_L1: 'EDU' }, geometry: null }, // 无坐标应被过滤
              ],
            },
          },
        }),
      ),
    })
    const list = await fetchAllFacilities()
    expect(list).toHaveLength(1)
    expect(list[0].facCode).toBe('A')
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
    createFeatureServerMock.mockReturnValue({
      queryFeatures: vi.fn((params, onSuccess) =>
        onSuccess({
          data: { featureSet: { features: makeServerFeatures({ EDU: 2, MED: 1, CUL: 1, WEL: 1, COM: 1 }) } },
        }),
      ),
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
    const queryFeatures = vi.fn((params, onSuccess) =>
      onSuccess({
        data: { featureSet: { features: makeServerFeatures({ EDU: 1, MED: 1, CUL: 1, WEL: 1, COM: 1 }) } },
      }),
    )
    createFeatureServerMock.mockReturnValue({ queryFeatures })

    const fakeMap = { removeLayer: vi.fn() }
    getMapMock.mockReturnValue(fakeMap)
    await loadFacilityLayers()
    fakeMap.removeLayer.mockClear()
    await loadFacilityLayers()
    // 重建前先移除 5 个旧层
    expect(fakeMap.removeLayer).toHaveBeenCalledTimes(5)
  })
})
