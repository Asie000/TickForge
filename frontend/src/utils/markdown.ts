function escapeHtml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

/**
 * 行内格式渲染（防 XSS 优先）：
 * 1. 先保护反斜杠转义与行内代码为占位符，防止其中的 * | 等符号被当成 Markdown 或拆列；
 * 2. 再对剩余文本做 HTML 转义；
 * 3. 处理粗体/斜体（可嵌套已提取的行内代码占位符）；
 * 4. 最后回填转义字符与代码片段 HTML，还原后的字符不再参与二次匹配。
 */
function inlineFormat(s: string): string {
  const replacements: string[] = []
  const put = (html: string): string => {
    replacements.push(html)
    return `\uE000${replacements.length - 1}\uE001`
  }

  let text = s.replace(/\\([\\`*_[\]|#>~()+-])/g, (_m, ch: string) => put(escapeHtml(ch)))
  text = text.replace(/`([^`]+)`/g, (_m, code: string) =>
    put(`<code class="rounded bg-slate-800 px-1 text-sky-300">${escapeHtml(code)}</code>`),
  )

  let html = escapeHtml(text)
    .replace(/\*\*(.+?)\*\*/g, '<strong class="text-white font-semibold">$1</strong>')
    .replace(/(^|[^*])\*([^*]+?)\*(?!\*)/g, '$1<em>$2</em>')

  return html.replace(/\uE000(\d+)\uE001/g, (_m, idx: string) => replacements[Number(idx)] ?? '')
}

/**
 * 按未转义且不在反引号代码段内的 | 切分表格行，并去掉首尾边框管道产生的空单元格。
 */
function splitTableCells(row: string): string[] {
  const trimmed = row.trim()
  const rawCells: string[] = []
  let buf = ''
  let inCode = false

  for (let i = 0; i < trimmed.length; i++) {
    const ch = trimmed[i]
    if (ch === '\\' && i + 1 < trimmed.length) {
      buf += ch + trimmed[i + 1]
      i++
      continue
    }
    if (ch === '`') {
      inCode = !inCode
      buf += ch
      continue
    }
    if (ch === '|' && !inCode) {
      rawCells.push(buf)
      buf = ''
    } else {
      buf += ch
    }
  }
  rawCells.push(buf)

  if (trimmed.startsWith('|')) rawCells.shift()
  if (trimmed.endsWith('|') && !trimmed.endsWith('\\|')) rawCells.pop()
  return rawCells.map((c) => c.trim())
}

function isSeparatorCells(cells: string[]): boolean {
  return cells.length > 0 && cells.every((c) => /^:?-+:?$/.test(c))
}

function normalizeCells(cells: string[], width: number): string[] {
  const out = cells.slice(0, width)
  while (out.length < width) out.push('')
  return out
}

/**
 * 轻量安全 Markdown 渲染：支持 HTML 转义、反斜杠转义、粗体/斜体/行内代码嵌套、标题、列表、引用与容错表格。
 */
export function renderMarkdown(md: string): string {
  const lines = md.split(/\r?\n/)
  const out: string[] = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i]
    if (!line.trim()) {
      i++
      continue
    }
    if (line.startsWith('### ')) {
      out.push(`<h3 class="mt-4 mb-2 text-sm font-bold text-sky-300">${inlineFormat(line.slice(4))}</h3>`)
      i++
    } else if (line.startsWith('## ')) {
      out.push(`<h2 class="mt-5 mb-2 border-b border-slate-700 pb-1.5 text-base font-bold text-white">${inlineFormat(line.slice(3))}</h2>`)
      i++
    } else if (line.startsWith('# ')) {
      out.push(`<h1 class="mb-3 text-lg font-bold text-white">${inlineFormat(line.slice(2))}</h1>`)
      i++
    } else if (line.startsWith('> ')) {
      out.push(`<blockquote class="my-2 border-l-2 border-sky-500 bg-slate-900/60 px-3 py-2 text-xs text-slate-400">${inlineFormat(line.slice(2))}</blockquote>`)
      i++
    } else if (line.trim().startsWith('|')) {
      const tableLines: string[] = []
      while (i < lines.length && lines[i].trim().startsWith('|')) {
        tableLines.push(lines[i].trim())
        i++
      }
      const headerCells = splitTableCells(tableLines[0])
      if (tableLines.length >= 2 && headerCells.length > 0 && isSeparatorCells(splitTableCells(tableLines[1]))) {
        const width = headerCells.length
        out.push('<div class="my-2 overflow-x-auto"><table class="w-full text-left text-xs">')
        out.push('<thead class="bg-slate-800/80 text-slate-300"><tr>' + headerCells.map((c) => `<th class="px-2.5 py-1.5 border border-slate-700">${inlineFormat(c)}</th>`).join('') + '</tr></thead>')
        out.push('<tbody>')
        for (let r = 2; r < tableLines.length; r++) {
          const cells = splitTableCells(tableLines[r])
          if (isSeparatorCells(cells)) continue // 跳过重复/对齐分隔行
          const normalized = normalizeCells(cells, width)
          out.push('<tr class="hover:bg-slate-800/40">' + normalized.map((c) => `<td class="px-2.5 py-1.5 border border-slate-800 text-slate-200">${inlineFormat(c)}</td>`).join('') + '</tr>')
        }
        out.push('</tbody></table></div>')
      } else {
        // 孤立的管道行或缺少合法表头分隔行时按普通段落输出，绝不静默丢内容
        for (const raw of tableLines) {
          out.push(`<p class="my-1.5 text-xs text-slate-300">${inlineFormat(raw)}</p>`)
        }
      }
    } else if (line.startsWith('- ')) {
      out.push('<ul class="my-1 list-disc pl-5 text-xs text-slate-300 space-y-1">')
      while (i < lines.length && lines[i].startsWith('- ')) {
        out.push(`<li>${inlineFormat(lines[i].slice(2))}</li>`)
        i++
      }
      out.push('</ul>')
    } else {
      out.push(`<p class="my-1.5 text-xs text-slate-300">${inlineFormat(line)}</p>`)
      i++
    }
  }
  return out.join('\n')
}
