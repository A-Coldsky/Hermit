<script setup lang="ts">
import { computed, ref } from 'vue'
import { percent } from '../format'

export interface BarPoint {
  label: string
  success: number
  failure: number
}

const props = defineProps<{ points: BarPoint[]; height?: number; loading?: boolean }>()

const hovered = ref<number | null>(null)
const chartHeight = computed(() => props.height ?? 200)
const plotHeight = computed(() => Math.max(80, chartHeight.value - 48))

function niceMax(value: number): number {
  const step = 10 ** Math.floor(Math.log10(value))
  for (const m of [1, 2, 2.5, 5, 10]) {
    if (value <= m * step) {
      return m * step
    }
  }
  return value
}

const max = computed(() => niceMax(Math.max(1, ...props.points.map((p) => p.success + p.failure))))
/** 刻度只标整数，非整数的分位线不画，避免小量程时出现重复的数字。 */
const grid = computed(() =>
  [1, 0.75, 0.5, 0.25].filter((f) => Number.isInteger(max.value * f)).map((f) => ({ f, value: max.value * f })),
)

/** Y 轴标签按最大刻度位数自适应留白，避免 10000+ 数值向左溢出。 */
const yAxisWidth = computed(() => {
  const digits = String(max.value).length
  return Math.max(36, digits * 7 + 14)
})

const ticks = computed(() => {
  const n = props.points.length
  if (!n) {
    return new Set<number>()
  }
  const maxLabelLen = Math.max(...props.points.map((p) => p.label.length), 1)
  const target = maxLabelLen > 8 ? 5 : 7
  const every = Math.max(1, Math.ceil(n / target))
  const picked: number[] = []
  for (let i = 0; i < n; i += every) {
    picked.push(i)
  }
  const last = n - 1
  if (picked[picked.length - 1] !== last) {
    // 末位与倒数第二个刻度距离过近时替换倒数第二个，避免相邻长标签重叠
    if (picked.length > 1 && last - picked[picked.length - 1] < Math.ceil(every * 0.65)) {
      picked[picked.length - 1] = last
    } else {
      picked.push(last)
    }
  }
  return new Set(picked)
})

const totals = computed(() =>
  props.points.reduce((acc, p) => ({ success: acc.success + p.success, failure: acc.failure + p.failure }), {
    success: 0,
    failure: 0,
  }),
)

const hoveredPoint = computed(() => (hovered.value !== null ? props.points[hovered.value] ?? null : null))
const hoveredTotal = computed(() => (hoveredPoint.value ? hoveredPoint.value.success + hoveredPoint.value.failure : 0))

function pct(value: number): string {
  return `${(value / max.value) * 100}%`
}

const tipStyle = computed(() => {
  if (hovered.value === null || !props.points.length) {
    return { left: '0%' }
  }
  const ratio = (hovered.value + 0.5) / props.points.length
  // 首尾柱子防溢出：贴近左/右边缘时收拢定位偏移，避免提示框被容器裁切
  if (ratio <= 0.16) {
    return { left: `${Math.max(ratio * 100, 2)}%`, transform: 'translate(0, -100%)' }
  }
  if (ratio >= 0.84) {
    return { left: `${Math.min(ratio * 100, 98)}%`, transform: 'translate(-100%, -100%)' }
  }
  return { left: `${ratio * 100}%`, transform: 'translate(-50%, -100%)' }
})
</script>

<template>
  <div class="chart" :style="{ height: `${chartHeight}px`, '--y-axis': `${yAxisWidth}px` }">
    <div v-if="!points.length" class="empty hm-muted">{{ loading ? '' : '所选范围内没有调用数据' }}</div>
    <template v-else>
      <div class="legend">
        <span><i class="sw ok" />成功 <b class="num">{{ totals.success }}</b></span>
        <span><i class="sw bad" />失败 <b class="num">{{ totals.failure }}</b></span>
      </div>
      <div class="plot" :style="{ height: `${plotHeight}px` }">
        <div class="grid">
          <div v-for="line in grid" :key="line.f" class="line" :style="{ bottom: `${line.f * 100}%` }">
            <span class="y num">{{ line.value }}</span>
          </div>
          <div class="line base" />
        </div>
        <div class="bars" @mouseleave="hovered = null">
          <div
            v-for="(point, index) in points"
            :key="`${index}-${point.label}`"
            class="col"
            tabindex="0"
            :aria-label="`${point.label}：成功 ${point.success}，失败 ${point.failure}`"
            @mouseenter="hovered = index"
            @focus="hovered = index"
            @blur="hovered === index && (hovered = null)"
          >
            <div v-if="point.success + point.failure === 0" class="stub" />
            <div v-else class="stack" :style="{ height: pct(point.success + point.failure) }">
              <div class="seg bad" :style="{ flexGrow: point.failure }" />
              <div class="seg ok" :style="{ flexGrow: point.success }" />
            </div>
          </div>
        </div>
        <div v-if="hoveredPoint" class="tip" :style="tipStyle">
          <strong>{{ hoveredPoint.label }}</strong>
          <span><i class="sw ok" />成功 <b class="num">{{ hoveredPoint.success }}</b></span>
          <span><i class="sw bad" />失败 <b class="num">{{ hoveredPoint.failure }}</b></span>
          <span v-if="hoveredTotal > 0" class="tip-foot">
            合计 <b class="num">{{ hoveredTotal }}</b> · 失败率 <b class="num">{{ percent(hoveredPoint.failure / hoveredTotal) }}</b>
          </span>
        </div>
      </div>
      <div class="axis hm-muted">
        <span
          v-for="(point, index) in points"
          :key="`${index}-${point.label}`"
          class="tick"
          :class="{ first: index === 0, last: index === points.length - 1 }"
        >
          {{ ticks.has(index) ? point.label : '' }}
        </span>
      </div>
    </template>
  </div>
</template>

<style scoped>
.chart {
  position: relative;
  display: flex;
  flex-direction: column;
}

.legend {
  display: flex;
  gap: 16px;
  justify-content: flex-end;
  font-size: 12px;
  color: var(--hm-muted);
  height: 18px;
  margin-bottom: 6px;
}

.legend b {
  color: var(--hm-text);
  font-weight: 600;
  margin-left: 2px;
}

.sw {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 2px;
  margin-right: 6px;
  vertical-align: 0;
}

.sw.ok {
  background: var(--hm-chart-ok);
}

.sw.bad {
  background: var(--hm-chart-bad);
}

.plot {
  position: relative;
  margin-left: var(--y-axis, 36px);
}

.grid {
  position: absolute;
  inset: 0;
  pointer-events: none;
}

.line {
  position: absolute;
  left: 0;
  right: 0;
  border-top: 1px dashed var(--hm-chart-grid);
}

.line.base {
  bottom: 0;
  border-top: 1px solid var(--hm-border);
}

.y {
  position: absolute;
  left: calc(var(--y-axis, 36px) * -1);
  width: calc(var(--y-axis, 36px) - 6px);
  top: -8px;
  text-align: right;
  font-size: 11px;
  color: var(--hm-muted);
  white-space: nowrap;
}

.bars {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: flex-end;
}

.col {
  flex: 1;
  height: 100%;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  min-width: 0;
  outline: none;
  transition: opacity 0.14s var(--hm-ease), background-color 0.14s var(--hm-ease);
}

.bars:hover .col:not(:hover),
.bars:focus-within .col:not(:focus):not(:hover) {
  opacity: 0.42;
}

.col:hover,
.col:focus-visible {
  background: linear-gradient(180deg, transparent, color-mix(in srgb, var(--el-color-primary) 9%, transparent));
  border-radius: 6px 6px 0 0;
}

.stack {
  width: 62%;
  max-width: 44px;
  display: flex;
  flex-direction: column;
  border-radius: 5px 5px 2px 2px;
  overflow: hidden;
  min-height: 3px;
}

.seg {
  flex-basis: 0;
}

.seg.ok {
  background: linear-gradient(180deg, var(--hm-chart-ok-top), var(--hm-chart-ok));
}

.seg.bad {
  background: linear-gradient(180deg, var(--hm-chart-bad-top), var(--hm-chart-bad));
}

.stub {
  width: 62%;
  max-width: 44px;
  height: 3px;
  border-radius: 2px;
  background: var(--hm-chart-grid);
}

.tip {
  position: absolute;
  top: -6px;
  display: flex;
  flex-direction: column;
  gap: 3px;
  background: var(--hm-tip-bg);
  color: var(--hm-tip-text);
  border: 1px solid var(--hm-tip-border);
  border-radius: 9px;
  padding: 8px 11px;
  font-size: 12px;
  white-space: nowrap;
  box-shadow: var(--hm-shadow-lg);
  pointer-events: none;
  z-index: 4;
}

.tip strong {
  color: var(--hm-tip-strong);
  font-weight: 600;
}

.tip b {
  color: var(--hm-tip-strong);
}

.tip-foot {
  margin-top: 2px;
  padding-top: 4px;
  border-top: 1px solid rgba(255, 255, 255, 0.1);
  font-size: 11px;
  opacity: 0.9;
}

.axis {
  display: flex;
  margin-left: var(--y-axis, 36px);
  margin-top: 8px;
  font-size: 11.5px;
  height: 16px;
}

.tick {
  flex: 1;
  text-align: center;
  white-space: nowrap;
  overflow: visible;
  min-width: 0;
}

.tick.first {
  text-align: left;
}

.tick.last {
  text-align: right;
}

.empty {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
}
</style>
