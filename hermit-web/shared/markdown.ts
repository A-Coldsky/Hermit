/**
 * 零外部依赖、防 XSS 的安全 Markdown 渲染器（供规则包人工说明只读展示）。
 *
 * 安全约束：
 * 1. 所有输入文本一律先做 HTML 实体转义，禁止原始 HTML 标签透出；
 * 2. 链接仅允许 http://、https://、mailto: 协议，拒绝 javascript:/data:/vbscript: 等危险协议，
 *    并统一附加 target="_blank" rel="noopener noreferrer nofollow"；
 * 3. 不渲染外部远程 <img>，避免控制台内网页面发起外联请求或泄漏 Referer。
 */

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function safeLinkHref(rawUrl: string): string | null {
  const trimmed = rawUrl.trim()
  if (!trimmed) {
    return null
  }
  // 去掉可能被插入的控制字符与空白后再检查协议
  const normalized = trimmed.replace(/[\u0000-\u0020]+/g, '')
  if (/^(https?:\/\/|mailto:)/i.test(normalized)) {
    return trimmed
  }
  return null
}

function renderInline(raw: string): string {
  // 1. 提取行内代码段，避免代码里的 * / _ / [] 被再次解析
  const codeTokens: string[] = []
  let text = raw.replace(/`([^`\n]+)`/g, (_m, code: string) => {
    const idx = codeTokens.length
    codeTokens.push(`<code>${escapeHtml(code)}</code>`)
    return `\u0001CODE${idx}\u0002`
  })

  // 2. 转义剩余全部文本（阻断一切原始 HTML / script / onerror）
  text = escapeHtml(text)

  // 3. 图片语法 ![alt](url) 不发起外联图片请求，降级为纯文本标注
  text = text.replace(/!\[([^\]]*)\]\(([^)\s]+)\)/g, (_m, alt: string) => {
    return alt ? `[图片: ${alt}]` : '[图片]'
  })

  // 4. 链接 [label](url)（url 已由步骤 2 转义，先还原 &amp; 再做协议白名单校验）
  text = text.replace(/\[([^\]]+)\]\(([^)]+)\)/g, (_m, label: string, rawHref: string) => {
    const decoded = rawHref
      .replace(/&amp;/g, '&')
      .replace(/&quot;/g, '"')
      .replace(/&#39;/g, "'")
      .replace(/&lt;/g, '<')
      .replace(/&gt;/g, '>')
    const safe = safeLinkHref(decoded)
    if (!safe) {
      return label
    }
    return `<a href="${escapeHtml(safe)}" target="_blank" rel="noopener noreferrer nofollow">${label}</a>`
  })

  // 5. 粗体、删除线、斜体
  text = text.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>')
  text = text.replace(/~~([^~\n]+)~~/g, '<del>$1</del>')
  text = text.replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>')

  // 6. 还原行内代码占位符
  return text.replace(/\u0001CODE(\d+)\u0002/g, (_m, idx: string) => codeTokens[Number(idx)] ?? '')
}

function isTableSeparator(line: string): boolean {
  const trimmed = line.trim()
  if (!trimmed.includes('|')) {
    return false
  }
  const cells = splitTableRow(trimmed)
  return cells.length > 0 && cells.every((cell) => /^:?-{3,}:?$/.test(cell))
}

function splitTableRow(line: string): string[] {
  let trimmed = line.trim()
  if (trimmed.startsWith('|')) {
    trimmed = trimmed.slice(1)
  }
  if (trimmed.endsWith('|')) {
    trimmed = trimmed.slice(0, -1)
  }
  return trimmed.split('|').map((cell) => cell.trim())
}

function isBlockStart(line: string, nextLine: string | undefined): boolean {
  const trimmed = line.trim()
  if (!trimmed) {
    return true
  }
  if (/^```/.test(trimmed)) {
    return true
  }
  if (/^#{1,6}\s+/.test(trimmed)) {
    return true
  }
  if (/^([-*_])\1{2,}$/.test(trimmed)) {
    return true
  }
  if (/^>\s?/.test(trimmed)) {
    return true
  }
  if (/^[-*+]\s+/.test(trimmed)) {
    return true
  }
  if (/^\d+\.\s+/.test(trimmed)) {
    return true
  }
  if (trimmed.includes('|') && nextLine !== undefined && isTableSeparator(nextLine)) {
    return true
  }
  return false
}

export function renderMarkdown(source: string | null | undefined): string {
  if (!source || !source.trim()) {
    return ''
  }
  const lines = source.replace(/\r\n?/g, '\n').split('\n')
  const out: string[] = []
  let i = 0

  while (i < lines.length) {
    const line = lines[i]
    const trimmed = line.trim()

    if (!trimmed) {
      i++
      continue
    }

    // 围栏代码块 ```
    const fence = trimmed.match(/^```([A-Za-z0-9_+-]*)/)
    if (fence) {
      const lang = fence[1] ? ` class="language-${escapeHtml(fence[1])}"` : ''
      const codeLines: string[] = []
      i++
      while (i < lines.length && !/^```/.test(lines[i].trim())) {
        codeLines.push(lines[i])
        i++
      }
      if (i < lines.length) {
        i++
      }
      out.push(`<pre><code${lang}>${escapeHtml(codeLines.join('\n'))}</code></pre>`)
      continue
    }

    // 标题 # ~ ######
    const heading = trimmed.match(/^(#{1,6})\s+(.*)$/)
    if (heading) {
      const level = heading[1].length
      out.push(`<h${level}>${renderInline(heading[2].trim())}</h${level}>`)
      i++
      continue
    }

    // 分割线 --- / *** / ___
    if (/^([-*_])\1{2,}$/.test(trimmed)) {
      out.push('<hr>')
      i++
      continue
    }

    // 引用块 >
    if (/^>\s?/.test(trimmed)) {
      const quoteLines: string[] = []
      while (i < lines.length && /^>\s?/.test(lines[i].trim())) {
        quoteLines.push(lines[i].trim().replace(/^>\s?/, ''))
        i++
      }
      out.push(`<blockquote>${quoteLines.map((l) => renderInline(l)).join('<br>')}</blockquote>`)
      continue
    }

    // 表格
    if (trimmed.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const headers = splitTableRow(trimmed)
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].trim() && lines[i].includes('|')) {
        rows.push(splitTableRow(lines[i]))
        i++
      }
      const thead = `<thead><tr>${headers.map((h) => `<th>${renderInline(h)}</th>`).join('')}</tr></thead>`
      const tbody = rows.length
        ? `<tbody>${rows
            .map(
              (r) =>
                `<tr>${headers.map((_h, idx) => `<td>${renderInline(r[idx] ?? '')}</td>`).join('')}</tr>`,
            )
            .join('')}</tbody>`
        : ''
      out.push(`<div class="md-table-wrap"><table>${thead}${tbody}</table></div>`)
      continue
    }

    // 无序列表
    if (/^[-*+]\s+/.test(trimmed)) {
      const items: string[] = []
      while (i < lines.length && /^[-*+]\s+/.test(lines[i].trim())) {
        items.push(`<li>${renderInline(lines[i].trim().replace(/^[-*+]\s+/, ''))}</li>`)
        i++
      }
      out.push(`<ul>${items.join('')}</ul>`)
      continue
    }

    // 有序列表
    if (/^\d+\.\s+/.test(trimmed)) {
      const items: string[] = []
      while (i < lines.length && /^\d+\.\s+/.test(lines[i].trim())) {
        items.push(`<li>${renderInline(lines[i].trim().replace(/^\d+\.\s+/, ''))}</li>`)
        i++
      }
      out.push(`<ol>${items.join('')}</ol>`)
      continue
    }

    // 普通段落
    const paraLines: string[] = [trimmed]
    i++
    while (i < lines.length && !isBlockStart(lines[i], lines[i + 1])) {
      paraLines.push(lines[i].trim())
      i++
    }
    out.push(`<p>${paraLines.map((l) => renderInline(l)).join('<br>')}</p>`)
  }

  return out.join('\n')
}
