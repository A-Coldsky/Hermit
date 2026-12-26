<template>
  <div class="sea" aria-hidden="true">
    <svg viewBox="0 0 1440 860" preserveAspectRatio="none">
      <defs>
        <linearGradient id="current" x2="1" y2=".2">
          <stop stop-color="#6bdfe5" />
          <stop offset=".56" stop-color="currentColor" />
          <stop offset="1" stop-color="#84ece1" />
        </linearGradient>
      </defs>
      <g fill="none" stroke="url(#current)" stroke-width="1">
        <path v-for="n in 26" :key="n" :opacity=".46 - n * .014"
          :d="`M-10 ${554 + n * 15} C310 ${846 + n * 6} 485 ${765 - n * 4} 797 ${739 + n * 6}
            S1280 ${465 + n * 19} 1450 ${613 + n * 9}`" />
        <path v-for="n in 14" :key="'up' + n" :opacity=".21 - n * .013"
          :d="`M740 -10 C1050 ${366 - n * 12} 1260 ${95 - n * 15} 1450 ${242 - n * 12}`" />
      </g>
      <g fill="#acede9" opacity=".6">
        <circle cx="220" cy="123" r="2" /><circle cx="96" cy="434" r="3" />
        <circle cx="717" cy="214" r="1.6" /><circle cx="1358" cy="296" r="2" />
        <circle cx="555" cy="711" r="2.5" /><circle cx="1212" cy="654" r="2.5" />
      </g>
    </svg>
  </div>
</template>

<style scoped>
.sea {
  position: absolute;
  inset: 0;
  pointer-events: none;
  color: var(--hm-data-bright);
  background:
    radial-gradient(ellipse at 14% 2%, color-mix(in srgb, currentColor 28%, transparent), transparent 58%),
    radial-gradient(ellipse at 93% 100%, color-mix(in srgb, currentColor 24%, transparent), transparent 47%),
    linear-gradient(145deg, var(--hm-sidebar), #061420);
}

svg {
  width: 100%;
  height: 100%;
  display: block;
}
</style>
