/**
 * 装配回归：`App.vue` 只从各模块的 index（barrel）取方法，barrel 少导出一个方法，
 * 构建能过（静态引入会报错，动态 import 不会），单测也能过（直接 import 子模块），
 * 但用户一点按钮就是 `undefined is not a function`——图层对比就栽在这。
 * 这里按 App.vue 的实际使用面把 barrel 导出一一对上。
 */
import { describe, it, expect } from 'vitest'
import * as themeViz from '../index'

describe('theme-viz barrel 导出面', () => {
  it('图层对比三方法必须再导出（T-045 / FR-M3-06）', () => {
    expect(typeof themeViz.enterCompare).toBe('function')
    expect(typeof themeViz.exitCompare).toBe('function')
    expect(typeof themeViz.isCompareActive).toBe('function')
  })

  it('App.vue 用到的其它方法齐全（缺失即装配断裂）', () => {
    for (const name of [
      'applyHeatmap',
      'clearHeatmap',
      'applyCluster',
      'clearCluster',
      'applyClassBreaks',
      'clearClassBreaks',
      'loadChartData',
      'buildPieOption',
      'buildBarOption',
      'highlightCategory',
      'locateDistrict',
    ]) {
      expect(typeof themeViz[name], `theme-viz 缺少导出：${name}`).toBe('function')
    }
  })
})
