import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import Components from 'unplugin-vue-components/vite'
import { ElementPlusResolver } from 'unplugin-vue-components/resolvers'
import type { BuildEnvironmentOptions, PluginOption } from 'vite'

export const sharedDir = fileURLToPath(new URL('./shared', import.meta.url))

/**
 * 两套页面共用的插件。Element Plus 按模板里用到的组件和 v-loading 指令引入 JS 与样式，
 * 不再整包加载；ElMessage / ElMessageBox 这类函数式调用的样式在各自 main.ts 里补上。
 */
export function webPlugins(): PluginOption[] {
  return [
    vue(),
    Components({
      dirs: [],
      dts: false,
      resolvers: [ElementPlusResolver({ importStyle: 'css', directives: true })],
    }),
  ]
}

/** 后端 ConsoleUi / AdminUiController 只放行 [A-Za-z0-9._-] 文件名，这里把 Rolldown 的 `~` 分隔符清洗为 `-` 并限制长度。 */
function safeChunkName(name: string): string {
  const cleaned = name
    .replace(/[^A-Za-z0-9._-]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 40)
  return cleaned || 'chunk'
}

/**
 * 统一的生产构建分包配置：将高频共享的 Vue 框架、首屏基础依赖、Element Plus 表格与公共控件、
 * 以及 `@shared` 共享层收敛为少量可长期 `immutable` 缓存的稳定分块，消除数十个 <2 KiB
 * 的零碎 `css-*` / helper 请求瀑布，同时保持各路由页面的按需懒加载。
 */
export function webBuild(outDir: string): BuildEnvironmentOptions {
  return {
    outDir,
    emptyOutDir: true,
    rolldownOptions: {
      output: {
        chunkFileNames: (chunk) => `assets/${safeChunkName(chunk.name)}-[hash].js`,
        assetFileNames: (asset) => {
          const raw = asset.names?.[0] ?? 'asset'
          const dot = raw.lastIndexOf('.')
          const base = dot > 0 ? raw.slice(0, dot) : raw
          const ext = dot > 0 ? raw.slice(dot) : ''
          return `assets/${safeChunkName(base)}-[hash]${ext}`
        },
        codeSplitting: {
          groups: [
            {
              name: 'vue-vendor',
              priority: 50,
              test: /[\\/]node_modules[\\/](vue|@vue|vue-router)[\\/]/,
            },
            {
              name: 'vendor-init',
              priority: 45,
              tags: ['$initial'],
              test: /[\\/]node_modules[\\/]/,
            },
            {
              name: 'shared-init',
              priority: 44,
              tags: ['$initial'],
              test: /[\\/]hermit-web[\\/]shared[\\/]/,
            },
            {
              // 按实际使用入口拆分共享依赖，避免按钮、浮层等把整张表格拉进概览。
              name: 'el-table',
              entriesAware: true,
              entriesAwareMergeThreshold: 24 * 1024,
              priority: 35,
              test: /[\\/]node_modules[\\/]element-plus[\\/](es[\\/]components[\\/]table|theme-chalk[\\/]el-table)/,
            },
            {
              name: 'el-icons',
              priority: 30,
              test: /[\\/]node_modules[\\/]@element-plus[\\/]icons-vue[\\/]/,
              entriesAware: true,
              entriesAwareMergeThreshold: 24 * 1024,
            },
            {
              name: 'el-ui',
              priority: 25,
              test: /[\\/]node_modules[\\/]/,
              minShareCount: 2,
              entriesAware: true,
              entriesAwareMergeThreshold: 48 * 1024,
            },
            {
              name: 'shared-ui',
              priority: 20,
              test: /[\\/]hermit-web[\\/]shared[\\/]/,
              minShareCount: 2,
              entriesAware: true,
              entriesAwareMergeThreshold: 24 * 1024,
            },
          ],
        },
      },
    },
  }
}
