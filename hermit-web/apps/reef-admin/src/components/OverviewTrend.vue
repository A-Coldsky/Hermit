<script setup lang="ts">
import { computed, ref, useId } from 'vue'
import { ArrowRight } from '@element-plus/icons-vue'
import HmSegmented from '@shared/components/HmSegmented.vue'
import type { BarPoint } from '@shared/components/BarChart.vue'
import { percent } from '@shared/format'

const props = defineProps<{ points: BarPoint[]; loading: boolean; failed: boolean }>()
const fillId = 'tide-' + useId()
const options = [{ value: 'calls', label: '调用量' }, { value: 'rate', label: '失败率' }]
const metric = ref('calls')
const rate = computed(() => metric.value === 'rate')
const current = ref<number | null>(null)
const days = computed(() => props.points.map(point => {
  const total = point.success + point.failure
  return { ...point, total, value: rate.value ? (total ? 100 * point.failure / total : null) : total }
}))
const hasCalls = computed(() => days.value.some(day => day.total > 0))
const ceiling = computed(() => {
  const peak = Math.max(0, ...days.value.map(p => p.value ?? 0)) || 1
  const scale = 10 ** Math.floor(Math.log10(peak))
  return ([1, 2, 2.5, 5, 10].find(v => v * scale >= peak) ?? 10) * scale
})
const compactNumber = new Intl.NumberFormat('zh-CN', { notation: 'compact', maximumFractionDigits: 2 })
function tickLabel(value: number) {
  if (rate.value) return Number(value.toPrecision(4)) + '%'
  return value >= 10000 ? compactNumber.format(value) : value.toLocaleString('zh-CN')
}
const ticks = computed(() => [1, .75, .5, .25, 0]
  .map(frac => ({ top: 100 - frac * 100 + '%', value: frac * ceiling.value }))
  .filter(tick => rate.value || Number.isInteger(tick.value)))
const dots = computed(() => days.value.map((day, i, all) => ({
  ...day,
  x: all.length === 1 ? 50 : 100 * i / (all.length - 1),
  y: day.value === null ? null : 100 - 100 * day.value / ceiling.value,
})))
// 无调用的日期没有失败率，曲线在缺口处分段。控制点沿水平方向布置，避免插值越过相邻极值。
const curves = computed(() => {
  const paths: { line: string; area: string }[] = []
  let start = 0
  let line = ''
  dots.value.forEach((dot, i, all) => {
    if (dot.y === null) return
    const prev = all[i - 1]
    if (!prev || prev.y === null) {
      start = dot.x
      line = `M${dot.x} ${dot.y}`
    } else {
      const half = (dot.x - prev.x) * .42
      line += ` C${prev.x + half} ${prev.y} ${dot.x - half} ${dot.y} ${dot.x} ${dot.y}`
    }
    if (all[i + 1]?.y == null) paths.push({ line, area: line + ` V100 H${start} Z` })
  })
  return paths
})
const focused = computed(() => current.value === null ? null : dots.value[current.value])
function summary(point: BarPoint) {
  const n = point.success + point.failure
  return n ? `${point.label}　成功 ${point.success}　失败 ${point.failure}　失败率 ${percent(point.failure / n)}` : point.label + '　暂无调用'
}
</script>

<template>
  <section class="hm-card trend" :class="{ rate }">
    <div class="hm-card-title">
      <h2>每日调用趋势</h2>
      <HmSegmented v-model="metric" size="sm" :options="options" aria-label="趋势指标" />
    </div>
    <div v-if="!hasCalls" class="no-data hm-muted">
      {{ loading ? '正在读取调用数据…' : failed ? '未能读取调用数据' : '所选范围内没有调用数据' }}
    </div>
    <template v-else>
      <div class="caption hm-muted" aria-live="polite">
        <span v-if="focused">{{ summary(focused) }}</span>
        <span v-else><i />{{ rate ? '每日失败率 · 无调用的日期留空' : '每日调用量 · 成功与失败合计' }}</span>
        <router-link to="/tide">查看 Tide <el-icon><ArrowRight /></el-icon></router-link>
      </div>
      <div class="plot" @mouseleave="current = null">
        <div v-for="tick in ticks" :key="tick.top" class="rule" :style="{ top: tick.top }">
          <span>{{ tickLabel(tick.value) }}</span>
        </div>
        <svg class="lines" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
          <defs>
            <linearGradient :id="fillId" x1="0" x2="0" y1="0" y2="1">
              <stop stop-color="currentColor" stop-opacity=".23" />
              <stop offset="1" stop-color="currentColor" stop-opacity=".015" />
            </linearGradient>
          </defs>
          <g v-for="curve in curves" :key="curve.line">
            <path :d="curve.area" :fill="`url(#${fillId})`" />
            <path :d="curve.line" stroke="currentColor" stroke-width="2.6" fill="none" vector-effect="non-scaling-stroke" />
          </g>
        </svg>
        <div v-for="(point, i) in dots" :key="point.label"
          class="day" :class="{ active: current === i, start: point.x === 0, end: point.x === 100 }"
          :style="{ left: point.x + '%', width: ((point.x === 0 || point.x === 100 ? 50 : 100) / Math.max(1, dots.length - 1)) + '%' }"
          tabindex="0" role="img" :aria-label="summary(point)"
          @focus="current = i" @blur="current = null" @mouseenter="current = i"
        >
          <span v-if="point.y !== null" class="marker" :style="{ top: point.y + '%' }" />
          <span class="date">{{ point.label }}</span>
        </div>
      </div>
    </template>
    <router-link v-if="!hasCalls" to="/tide" class="more">查看 Tide <el-icon><ArrowRight /></el-icon></router-link>
  </section>
</template>

<style scoped>
.trend {
  --stroke: var(--hm-data-bright);
  display: flex;
  flex-direction: column;
  min-width: 0;
  container-type: inline-size;
}
.trend.rate { --stroke: var(--hm-chart-bad); }
.hm-card-title { margin: 0 0 8px; }
h2 { font: inherit; margin: 0; }
.caption, .more, .no-data { font-size: 12px; }
.caption, .caption a, .more { display: flex; align-items: center; justify-content: space-between; gap: 4px; }
.caption { flex-wrap: wrap; min-height: 22px; }
.caption i:not(.el-icon) { display: inline-block; width: 8px; height: 8px; background: var(--stroke); border-radius: 50%; margin-right: 7px; }
.no-data { display: grid; place-items: center; flex: 1; min-height: 170px; }
.more { align-self: flex-end; }
.plot { position: relative; margin: 23px 20px 29px 52px; min-height: 159px; flex: 1; }
.rule { position: absolute; width: 100%; border-top: 1px dashed var(--hm-border); }
.rule span, .date { font-size: 11.5px; color: var(--hm-muted); position: absolute; white-space: nowrap; }
.rule span { right: calc(100% + 10px); transform: translateY(-50%); }
.lines { position: absolute; inset: 0; width: 100%; height: 100%; color: var(--stroke); overflow: visible; }
.day { position: absolute; inset-block: 0; --pos: 50%; transform: translateX(-50%); }
.day.start { transform: none; --pos: 0%; }
.day.end { transform: translateX(-100%); --pos: 100%; }
.day:hover, .day:focus-visible { outline: none; }
.day.active::before { content: ''; position: absolute; height: 100%; left: var(--pos); border-left: 1px dashed var(--stroke); }
.marker, .date { left: var(--pos); transform: translate(-50%, -50%); }
.marker {
  width: 9px;
  height: 9px;
  border: 2px solid var(--stroke);
  background: var(--hm-surface);
  border-radius: 50%;
  position: absolute;
}
.day.active .marker { background: var(--stroke); box-shadow: 0 0 0 5px color-mix(in srgb, var(--stroke) 18%, transparent); }
.date { top: calc(100% + 20px); }
.day.active .date { color: var(--hm-text); font-weight: 650; }
@container (max-width: 460px) {
  .day:nth-child(even):not(.start, .end, .active) .date { visibility: hidden; }
}
</style>
