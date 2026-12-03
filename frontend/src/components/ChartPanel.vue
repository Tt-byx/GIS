<script setup>
/**
 * 图表面板（FR-M3-05；T-048）：ECharts 容器，容器高度固定 220px。
 * 纯展示组件（AR-15：不 import modules）：数据与事件回调经 props 注入，点击经 emit 上抛。
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'

const props = defineProps({
  /** ECharts option（由 modules/theme-viz/chartLink.js 构建后传入） */
  option: { type: Object, required: true },
  /** 面板标题 */
  title: { type: String, default: '统计图表' },
})

const emit = defineEmits(['chartClick'])

const container = ref(null)

/** @type {import('echarts').ECharts | null} ECharts 实例（非响应式，X-01 与地图同理不进 ref 深代理） */
let chart = null

function render() {
  if (!container.value || !props.option) {
    return
  }
  if (!chart) {
    // eslint-disable-next-line no-undef -- echarts 经 npm 引入，仅在运行时用
    chart = echarts.init(container.value)
    chart.on('click', (params) => emit('chartClick', params))
  }
  chart.setOption(props.option)
}

function handleResize() {
  if (chart) {
    chart.resize()
  }
}

/**
 * 只监听 window resize 不够：侧栏宽度变化（面板折叠、窗口分栏、浏览器缩放）
 * 不会触发 window.resize，ECharts 画布会停留在初始化时的宽度，
 * 表现为图右侧被切掉、坐标轴刻度被裁（2026-12-03 截图问题的直接原因之一）。
 */
let resizeObserver = null

onMounted(() => {
  render()
  window.addEventListener('resize', handleResize)
  if (typeof ResizeObserver !== 'undefined' && container.value) {
    resizeObserver = new ResizeObserver(() => {
      // 容器宽度未变时 ECharts 自己会跳过，不必额外去抖
      handleResize()
    })
    resizeObserver.observe(container.value)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
  if (chart) {
    chart.dispose()
    chart = null
  }
})

// 初次挂载时侧栏可能还在布局中（宽度为 0），下一帧再对齐一次尺寸
watch(
  () => props.option,
  () => {
    render()
    handleResize()
  },
  { deep: true },
)
</script>

<template>
  <section class="chart-panel">
    <header class="chart-panel__title">{{ title }}</header>
    <div ref="container" class="chart-panel__canvas" data-testid="chart-canvas"></div>
  </section>
</template>

<style scoped>
.chart-panel {
  background: #ffffff;
  border: 1px solid #e5e7eb;
  padding: 8px;
}
.chart-panel__title {
  font-size: 13px;
  color: #374151;
  padding: 4px 8px;
}
/* FR-M3-05 规则 1：容器高度固定 220px */
.chart-panel__canvas {
  height: 220px;
  width: 100%;
}
</style>
