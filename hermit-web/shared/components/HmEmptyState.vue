<script setup lang="ts">
import HermitDuet from './HermitDuet.vue'
import MascotCrab from './MascotCrab.vue'
import MascotShell from './MascotShell.vue'

/**
 * Hermit 品牌空态场景组件（纯内联 SVG，零外部图片请求，明暗主题原生适配）。
 * - calm：潮平风静（小寄居蟹安坐珍珠壳中，适合无告警/无待办/暂无记录）
 * - shell：等待选壳（双色珍珠螺壳浮于礁石，适合暂无规则包/暂无 Key）
 * - search：海床寻觅（寄居蟹配 1.75px 放大镜弧线，适合筛选/搜索无结果）
 * - offline：静待连接（Reef × Crab 离线合影，适合未连接 Reef 或离线态）
 */
withDefaults(
  defineProps<{
    scene?: 'calm' | 'shell' | 'search' | 'offline'
    title: string
    description?: string
    compact?: boolean
  }>(),
  {
    scene: 'calm',
    description: '',
    compact: false,
  },
)
</script>

<template>
  <div class="hm-empty" :class="{ compact }" :data-scene="scene">
    <div class="hm-empty-art" aria-hidden="true">
      <HermitDuet v-if="scene === 'offline'" variant="scene" status="disconnected" :size="compact ? 64 : 76" />

      <svg v-else-if="scene === 'shell'" class="scene-svg" viewBox="0 0 180 100" width="164" height="92">
        <ellipse class="water-halo" cx="90" cy="54" rx="54" ry="34" />
        <g transform="translate(36 22) scale(0.84) rotate(-8 32 32)">
          <MascotShell tone="alt" />
        </g>
        <g transform="translate(86 16) scale(0.95) rotate(6 32 32)">
          <MascotShell tone="brand" />
        </g>
        <circle class="spark-dot" cx="46" cy="24" r="2" />
        <circle class="spark-dot soft" cx="139" cy="28" r="1.6" />
        <path class="tide-wave" d="M24 82 Q 56 75, 90 82 T 156 82" />
        <path class="tide-wave subtle" d="M40 89 Q 68 85, 96 89 T 144 89" />
      </svg>

      <svg v-else-if="scene === 'search'" class="scene-svg" viewBox="0 0 180 100" width="164" height="92">
        <ellipse class="water-halo" cx="88" cy="54" rx="50" ry="34" />
        <g transform="translate(46 21) scale(0.96)">
          <MascotShell tone="brand" />
          <MascotCrab />
        </g>
        <g class="magnifier">
          <circle cx="118" cy="40" r="13.5" class="lens-fill" />
          <circle cx="118" cy="40" r="13.5" class="lens-stroke" />
          <path d="M113 35.5 A 6.5 6.5 0 0 1 121 33.5" class="lens-glint" />
          <line x1="128" y1="50" x2="137.5" y2="59.5" class="lens-handle" />
        </g>
        <circle class="spark-dot" cx="44" cy="30" r="1.8" />
        <path class="tide-wave" d="M28 82 Q 60 76, 92 82 T 152 82" />
      </svg>

      <svg v-else class="scene-svg" viewBox="0 0 180 100" width="164" height="92">
        <ellipse class="water-halo" cx="90" cy="54" rx="52" ry="34" />
        <g transform="translate(58 20) scale(0.98)">
          <MascotShell tone="brand" />
          <MascotCrab />
        </g>
        <circle class="spark-dot" cx="46" cy="34" r="2" />
        <circle class="spark-dot soft" cx="134" cy="28" r="1.7" />
        <path class="tide-wave" d="M24 82 Q 56 75, 90 82 T 156 82" />
        <path class="tide-wave subtle" d="M44 89 Q 72 85, 100 89 T 140 89" />
      </svg>
    </div>

    <div class="hm-empty-title">{{ title }}</div>
    <p v-if="description" class="hm-empty-desc">{{ description }}</p>
    <div v-if="$slots.default" class="hm-empty-actions">
      <slot />
    </div>
  </div>
</template>

<style scoped>
.hm-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding: 40px 24px;
  border-radius: var(--hm-radius);
  border: 1px dashed var(--hm-border);
  background: color-mix(in srgb, var(--hm-surface) 72%, var(--hm-bg));
}

.hm-empty.compact {
  padding: 24px 18px;
}

.hm-empty-art {
  margin-bottom: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.scene-svg {
  display: block;
  overflow: visible;
}

.compact .scene-svg {
  width: 132px;
  height: 74px;
}

.water-halo {
  fill: var(--hm-duet-water);
}

.tide-wave {
  fill: none;
  stroke: var(--hm-brand);
  stroke-width: 2.2;
  stroke-linecap: round;
  opacity: 0.45;
}

.tide-wave.subtle {
  stroke-width: 1.5;
  opacity: 0.22;
}

.spark-dot {
  fill: var(--hm-brand);
  opacity: 0.55;
}

.spark-dot.soft {
  fill: var(--hm-accent);
  opacity: 0.5;
}

.lens-fill {
  fill: var(--hm-surface);
  fill-opacity: 0.65;
}

.lens-stroke {
  fill: none;
  stroke: var(--el-color-primary);
  stroke-width: 2.2;
}

.lens-glint {
  fill: none;
  stroke: var(--hm-brand-soft);
  stroke-width: 1.8;
  stroke-linecap: round;
}

.lens-handle {
  stroke: var(--el-color-primary);
  stroke-width: 3;
  stroke-linecap: round;
}

.hm-empty-title {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--hm-text);
  letter-spacing: -0.01em;
}

.hm-empty-desc {
  margin: 6px 0 0;
  max-width: 380px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--hm-muted);
}

.hm-empty-actions {
  margin-top: 16px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
}
</style>
