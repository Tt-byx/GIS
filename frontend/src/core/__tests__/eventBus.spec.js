/**
 * CHK-UNIT · T-040 DoD 3：事件常量与 04 §2.3 的 9 个白名单事件完全一致（AR-18）。
 * 断言写成"集合相等 + 数量相等"，多一个、少一个、拼错一个都会红。
 */
import { describe, it, expect, vi } from 'vitest'
import { EVENTS, eventBus } from '../eventBus'

/** 04 §2.3 事件名白名单（顺序无关，逐字比对） */
const WHITELIST = [
  'map:ready',
  'map:viewchange',
  'layer:visibilitychange',
  'basemap:change',
  'feature:select',
  'query:result',
  'theme:change',
  'analysis:result',
  'analysis:clearAll',
]

describe('T-040 事件总线', () => {
  it('事件常量恰为 9 个，且与 04 §2.3 白名单逐字一致', () => {
    const values = Object.values(EVENTS)
    expect(values).toHaveLength(9)
    expect([...values].sort()).toEqual([...WHITELIST].sort())
    // 常量名与事件名的对应关系也要对（防止 MAP_READY 绑到别的字符串）
    expect(EVENTS.MAP_READY).toBe('map:ready')
    expect(EVENTS.ANALYSIS_CLEAR_ALL).toBe('analysis:clearAll')
  })

  it('发布/订阅按事件名精确投递，off 后不再收到', () => {
    const handler = vi.fn()
    const other = vi.fn()
    eventBus.on(EVENTS.MAP_READY, handler)
    eventBus.on(EVENTS.THEME_CHANGE, other)

    eventBus.emit(EVENTS.MAP_READY, { center: [114.3, 30.5], zoom: 12 })

    expect(handler).toHaveBeenCalledTimes(1)
    expect(handler).toHaveBeenCalledWith({ center: [114.3, 30.5], zoom: 12 })
    expect(other).not.toHaveBeenCalled()

    eventBus.off(EVENTS.MAP_READY, handler)
    eventBus.emit(EVENTS.MAP_READY, { center: [114.3, 30.5], zoom: 13 })
    expect(handler).toHaveBeenCalledTimes(1)
  })
})
