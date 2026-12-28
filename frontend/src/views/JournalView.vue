<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import * as echarts from 'echarts'
import {
  createJournalEntry,
  deleteJournalEntry,
  downloadDailyReport,
  getJournalEntries,
  getJournalStats,
  previewDailyReport,
  saveDailyReport,
  syncJournalTrades,
  updateJournalEntry,
  type JournalEntry,
  type JournalStats,
  type RoundTrip,
} from '@/api/journal'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import { changeClass, fmtMoney, toNum } from '@/utils/format'
import { renderMarkdown } from '@/utils/markdown'

const market = useMarketStore()
const trading = useTradingStore()

const entries = ref<JournalEntry[]>([])
const stats = ref<JournalStats | null>(null)
const activeTab = ref<'losing' | 'all' | 'trips'>('losing')
const syncing = ref(false)
const filterTag = ref('')

// 情绪标签默认色板
const tagColorMap: Record<string, string> = {
  冷静: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30',
  顺势: 'bg-sky-500/15 text-sky-300 border-sky-500/30',
  追高: 'bg-amber-500/15 text-amber-300 border-amber-500/30',
  恐慌: 'bg-purple-500/15 text-purple-300 border-purple-500/30',
  FOMO: 'bg-orange-500/15 text-orange-300 border-orange-500/30',
  冲动: 'bg-rose-500/15 text-rose-300 border-rose-500/30',
  抄底: 'bg-teal-500/15 text-teal-300 border-teal-500/30',
  未标记: 'bg-slate-700/40 text-slate-400 border-slate-600/40',
}

const defaultTags = ['冷静', '顺势', '追高', '恐慌', 'FOMO', '冲动', '抄底', '未标记']

// 手动补录弹窗/编辑弹窗
const editorVisible = ref(false)
const editingId = ref<number | null>(null)
const form = reactive({
  symbol: '600519.SH',
  direction: 'BUY' as 'BUY' | 'SELL',
  price: 10.00,
  qty: 100,
  tradeDate: new Date().toISOString().slice(0, 10),
  emotionTag: '冷静',
  thesis: '',
  reviewNote: '',
})
const saving = ref(false)

// 亏损错题 inline 复盘草稿
const reviewDrafts = reactive<Record<number, string>>({})

// 日报弹窗
const reportVisible = ref(false)
const reportDate = ref(new Date().toISOString().slice(0, 10))
const reportMarkdown = ref('')
const reportHtml = computed(() => renderMarkdown(reportMarkdown.value))
const reportLoading = ref(false)
const savedReportPath = ref('')

const chartRef = ref<HTMLElement | null>(null)
let chart: echarts.ECharts | null = null
let resizeObserver: ResizeObserver | null = null

const tagOptions = computed(() => {
  const set = new Set([...defaultTags, ...(stats.value?.emotionTagOptions || [])])
  return Array.from(set)
})

const filteredEntries = computed(() =>
  filterTag.value ? entries.value.filter((e) => (e.emotionTag || '未标记') === filterTag.value) : entries.value,
)

function tagBadgeClass(tag?: string | null) {
  return tagColorMap[tag || '未标记'] || tagColorMap['未标记']
}

async function refreshAll() {
  try {
    const [list, st] = await Promise.all([getJournalEntries(), getJournalStats()])
    entries.value = list
    stats.value = st
    for (const t of st.losingRoundTrips) {
      if (!(t.openEntryId in reviewDrafts)) reviewDrafts[t.openEntryId] = t.reviewNote || ''
    }
    await nextTick()
    renderChart()
  } catch (e: any) {
    trading.pushToast('error', '加载错题本失败', e?.message)
  }
}

function renderChart() {
  if (!chartRef.value || !stats.value) return
  if (!chart) chart = echarts.init(chartRef.value)
  const items = stats.value.emotionStats.filter((s) => s.closedCount > 0)
  const labels = items.map((i) => i.tag)
  const pnl = items.map((i) => toNum(i.totalPnl))
  const winRate = items.map((i) => (i.winRatePct !== null ? toNum(i.winRatePct) : 0))
  chart.setOption(
    {
      backgroundColor: 'transparent',
      legend: { top: 0, textStyle: { color: '#cbd5e1' }, data: ['平仓累计盈亏', '胜率(%)'] },
      tooltip: { trigger: 'axis', backgroundColor: '#111827', borderColor: '#334155', textStyle: { color: '#e2e8f0' } },
      grid: { left: 60, right: 50, top: 36, bottom: 32 },
      xAxis: { type: 'category', data: labels, axisLabel: { color: '#cbd5e1' }, axisLine: { lineStyle: { color: '#334155' } } },
      yAxis: [
        { type: 'value', name: '盈亏', splitLine: { lineStyle: { color: '#1e293b' } }, axisLabel: { color: '#94a3b8' } },
        { type: 'value', name: '胜率%', min: 0, max: 100, splitLine: { show: false }, axisLabel: { color: '#94a3b8' } },
      ],
      series: [
        {
          name: '平仓累计盈亏',
          type: 'bar',
          barMaxWidth: 36,
          data: pnl.map((v) => ({
            value: v,
            itemStyle: { color: v >= 0 ? '#f43f5e' : '#10b981' },
          })),
        },
        {
          name: '胜率(%)',
          type: 'line',
          yAxisIndex: 1,
          data: winRate,
          lineStyle: { color: '#38bdf8', width: 2 },
          itemStyle: { color: '#38bdf8' },
        },
      ],
    },
    true,
  )
}

async function handleSync() {
  syncing.value = true
  try {
    const res = await syncJournalTrades()
    trading.pushToast('success', '同步模拟成交完成', `新增导入 ${res.inserted} 条，已存在跳过 ${res.skipped} 条`)
    await refreshAll()
  } catch (e: any) {
    trading.pushToast('error', '同步失败', e?.message)
  } finally {
    syncing.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    symbol: market.selectedSymbol || '600519.SH',
    direction: 'BUY',
    price: toNum(market.selectedQuote?.last) || 10,
    qty: market.selectedInstrument?.lotSize || 100,
    tradeDate: new Date().toISOString().slice(0, 10),
    emotionTag: '冷静',
    thesis: '',
    reviewNote: '',
  })
  editorVisible.value = true
}

function openEdit(e: JournalEntry) {
  editingId.value = e.id
  Object.assign(form, {
    symbol: e.symbol,
    direction: e.direction,
    price: toNum(e.price),
    qty: e.qty,
    tradeDate: e.tradeDate.slice(0, 10),
    emotionTag: e.emotionTag || '未标记',
    thesis: e.thesis || '',
    reviewNote: e.reviewNote || '',
  })
  editorVisible.value = true
}

async function handleSaveForm() {
  if (saving.value) return
  saving.value = true
  try {
    const payload = {
      symbol: form.symbol,
      direction: form.direction,
      price: Number(form.price),
      qty: Number(form.qty),
      tradeDate: form.tradeDate,
      emotionTag: form.emotionTag,
      thesis: form.thesis,
      reviewNote: form.reviewNote,
    }
    if (editingId.value !== null) {
      await updateJournalEntry(editingId.value, payload)
      trading.pushToast('success', '记录已更新')
    } else {
      await createJournalEntry(payload)
      trading.pushToast('success', '已录入错题本')
    }
    editorVisible.value = false
    await refreshAll()
  } catch (e: any) {
    trading.pushToast('error', '保存失败', e?.message)
  } finally {
    saving.value = false
  }
}

async function handleSaveReview(trip: RoundTrip) {
  const note = reviewDrafts[trip.openEntryId] || ''
  try {
    await updateJournalEntry(trip.openEntryId, {
      thesis: trip.thesis || '',
      emotionTag: trip.openEmotionTag || '未标记',
      reviewNote: note,
    })
    trading.pushToast('success', '复盘笔记已保存', trip.symbol)
    await refreshAll()
  } catch (e: any) {
    trading.pushToast('error', '复盘保存失败', e?.message)
  }
}

async function quickChangeTag(e: JournalEntry, tag: string) {
  try {
    await updateJournalEntry(e.id, { emotionTag: tag, thesis: e.thesis || '', reviewNote: e.reviewNote || '' })
    await refreshAll()
  } catch (err: any) {
    trading.pushToast('error', '标签更新失败', err?.message)
  }
}

async function handleDelete(id: number) {
  if (!window.confirm('确定删除这条错题本记录吗？')) return
  await deleteJournalEntry(id)
  await refreshAll()
}

async function openReport() {
  reportVisible.value = true
  savedReportPath.value = ''
  await loadReport()
}

async function loadReport() {
  reportLoading.value = true
  try {
    const res = await previewDailyReport(reportDate.value)
    reportMarkdown.value = res.markdown
  } catch (e: any) {
    trading.pushToast('error', '生成日报失败', e?.message)
  } finally {
    reportLoading.value = false
  }
}

async function handleSaveReportToServer() {
  try {
    const res = await saveDailyReport(reportDate.value)
    savedReportPath.value = res.savedPath
    trading.pushToast('success', '日报已保存到服务器磁盘', res.savedPath)
  } catch (e: any) {
    trading.pushToast('error', '保存日报失败', e?.message)
  }
}

async function handleDownloadReport() {
  try {
    await downloadDailyReport(reportDate.value)
  } catch (e: any) {
    trading.pushToast('error', '下载日报失败', e?.message)
  }
}

watch(stats, () => nextTick(renderChart), { deep: false })

onMounted(async () => {
  if (!market.initialized) market.boot().catch(() => {})
  await refreshAll()
  resizeObserver = new ResizeObserver(() => chart?.resize())
  if (chartRef.value) resizeObserver.observe(chartRef.value)
})

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  chart?.dispose()
  chart = null
})
</script>

<template>
  <div class="mx-auto max-w-[1700px] p-4">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-xl font-bold text-white">交易错题本与复盘日报</h1>
        <p class="mt-1 text-xs text-slate-400">记录买入逻辑与情绪标签，FIFO 配对平仓自动归因胜率与盈亏，找出让你亏钱的心态</p>
      </div>
      <div class="flex flex-wrap items-center gap-2 text-xs">
        <button
          class="rounded-lg border border-sky-500/40 bg-sky-500/10 px-3 py-2 font-medium text-sky-300 hover:bg-sky-500/20 disabled:opacity-50"
          :disabled="syncing"
          @click="handleSync"
        >
          {{ syncing ? '同步中...' : '⇅ 同步模拟盘成交' }}
        </button>
        <button class="rounded-lg bg-emerald-500/90 px-3 py-2 font-semibold text-slate-950 hover:bg-emerald-400" @click="openCreate">
          + 手动补录交易
        </button>
        <button class="rounded-lg bg-indigo-500 px-3 py-2 font-semibold text-white hover:bg-indigo-400" @click="openReport">
          📄 生成复盘日报
        </button>
      </div>
    </div>

    <!-- 顶部统计卡 -->
    <div class="mb-4 grid grid-cols-2 gap-3 md:grid-cols-5">
      <div class="tf-card p-3.5">
        <div class="text-xs text-slate-400">错题本记录数</div>
        <div class="mt-1 font-mono text-2xl font-bold text-white">{{ stats?.totalEntries || 0 }}</div>
        <div class="mt-1 text-[11px] text-slate-500">已打标签 {{ stats?.taggedEntries || 0 }} 条</div>
      </div>
      <div class="tf-card p-3.5">
        <div class="text-xs text-slate-400">复盘备注完成度</div>
        <div class="mt-1 font-mono text-2xl font-bold text-sky-300">{{ stats?.reviewedEntries || 0 }}<span class="text-sm text-slate-500"> / {{ stats?.totalEntries || 0 }}</span></div>
        <div class="mt-1 text-[11px] text-slate-500">已平仓回合 {{ stats?.closedCount || 0 }} 个</div>
      </div>
      <div class="tf-card p-3.5">
        <div class="text-xs text-slate-400">整体平仓胜率</div>
        <div class="mt-1 font-mono text-2xl font-bold text-white">
          {{ stats?.overallWinRatePct !== null && stats?.overallWinRatePct !== undefined ? toNum(stats.overallWinRatePct).toFixed(1) + '%' : '--' }}
        </div>
      </div>
      <div class="tf-card p-3.5">
        <div class="text-xs text-slate-400">累计平仓净盈亏</div>
        <div class="mt-1 font-mono text-2xl font-bold" :class="changeClass(toNum(stats?.totalRealizedPnl), market.upIsRed)">
          {{ fmtMoney(stats?.totalRealizedPnl) }}
        </div>
        <div class="mt-1 text-[11px] text-slate-500">含规则估算双边手续费</div>
      </div>
      <div class="tf-card p-3.5">
        <div class="text-xs text-slate-400">待复盘亏损错题</div>
        <div class="mt-1 font-mono text-2xl font-bold text-amber-400">{{ stats?.losingRoundTrips?.length || 0 }}</div>
        <div class="mt-1 text-[11px] text-slate-500">点击切到亏损错题复盘</div>
      </div>
    </div>

    <!-- 情绪归因图 + 表 -->
    <div class="mb-4 grid grid-cols-1 gap-4 xl:grid-cols-2">
      <div class="tf-card p-3">
        <div class="mb-1 text-sm font-semibold text-slate-200">情绪标签归因（按开仓买入时标签统计）</div>
        <div ref="chartRef" class="h-[260px] w-full" />
        <p v-if="!stats?.emotionStats?.some(s => s.closedCount > 0)" class="text-center text-xs text-slate-500">
          产生平仓回合后这里会展示不同心态的胜率与盈亏对比
        </p>
      </div>

      <div class="tf-card overflow-hidden">
        <div class="border-b border-tf-border px-4 py-3 text-sm font-semibold text-slate-200">标签胜率与盈亏比明细</div>
        <div class="max-h-[275px] overflow-auto">
          <table class="w-full text-left text-xs">
            <thead class="sticky top-0 bg-[#101724] text-slate-400">
              <tr>
                <th class="px-4 py-2">情绪标签</th>
                <th class="px-3 py-2 text-right">记录数</th>
                <th class="px-3 py-2 text-right">平仓回合</th>
                <th class="px-3 py-2 text-right">胜率</th>
                <th class="px-3 py-2 text-right">累计盈亏</th>
                <th class="px-3 py-2 text-right">盈亏比</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="s in stats?.emotionStats || []" :key="s.tag" class="border-t border-slate-800/70">
                <td class="px-4 py-2.5">
                  <span class="rounded-full border px-2 py-0.5 text-xs" :class="tagBadgeClass(s.tag)">{{ s.tag }}</span>
                </td>
                <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ s.entryCount }}</td>
                <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ s.closedCount }}</td>
                <td class="px-3 py-2.5 text-right font-mono text-slate-100">{{ s.winRatePct !== null ? toNum(s.winRatePct).toFixed(1) + '%' : '--' }}</td>
                <td class="px-3 py-2.5 text-right font-mono font-semibold" :class="changeClass(toNum(s.totalPnl), market.upIsRed)">{{ fmtMoney(s.totalPnl) }}</td>
                <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ s.profitLossRatio !== null ? toNum(s.profitLossRatio).toFixed(2) : '--' }}</td>
              </tr>
              <tr v-if="!stats?.emotionStats?.length">
                <td colspan="6" class="py-10 text-center text-slate-500">暂无记录，先点击“同步模拟盘成交”或“手动补录交易”</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <!-- 主体 Tab 区 -->
    <div class="tf-card overflow-hidden">
      <div class="flex flex-wrap items-center justify-between gap-2 border-b border-tf-border px-4 py-2.5">
        <div class="flex items-center gap-2 text-xs">
          <button
            class="rounded-md px-3 py-1.5 font-medium"
            :class="activeTab === 'losing' ? 'bg-amber-500/20 text-amber-300' : 'text-slate-400 hover:text-slate-200'"
            @click="activeTab = 'losing'"
          >
            🔍 亏损错题复盘 ({{ stats?.losingRoundTrips?.length || 0 }})
          </button>
          <button
            class="rounded-md px-3 py-1.5 font-medium"
            :class="activeTab === 'all' ? 'bg-sky-500/20 text-sky-300' : 'text-slate-400 hover:text-slate-200'"
            @click="activeTab = 'all'"
          >
            全部原始记录 ({{ entries.length }})
          </button>
          <button
            class="rounded-md px-3 py-1.5 font-medium"
            :class="activeTab === 'trips' ? 'bg-sky-500/20 text-sky-300' : 'text-slate-400 hover:text-slate-200'"
            @click="activeTab = 'trips'"
          >
            已平仓回合 ({{ stats?.recentRoundTrips?.length || 0 }})
          </button>
        </div>
        <div v-if="activeTab === 'all'" class="flex items-center gap-2 text-xs text-slate-400">
          按标签筛选
          <select v-model="filterTag" class="rounded border border-slate-700 bg-slate-900 px-2 py-1 text-xs text-slate-200 outline-none">
            <option value="">全部标签</option>
            <option v-for="t in tagOptions" :key="t" :value="t">{{ t }}</option>
          </select>
        </div>
      </div>

      <!-- 亏损错题卡片列表 -->
      <div v-if="activeTab === 'losing'" class="space-y-3 p-4">
        <div
          v-for="(trip, idx) in stats?.losingRoundTrips || []"
          :key="trip.openEntryId + '-' + idx"
          class="rounded-lg border border-slate-800 bg-slate-900/60 p-4"
        >
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex flex-wrap items-center gap-2 text-sm">
              <span class="rounded bg-emerald-500/15 px-2 py-0.5 text-xs font-bold text-emerald-300">亏损错题 #{{ idx + 1 }}</span>
              <span class="font-semibold text-white">{{ trip.symbol }}</span>
              <span class="font-mono text-xs text-slate-400">{{ trip.qty }} 股</span>
              <span class="font-mono text-xs text-slate-300">{{ toNum(trip.buyPrice) }} → {{ toNum(trip.sellPrice) }}</span>
              <span class="rounded-full border px-2 py-0.5 text-xs" :class="tagBadgeClass(trip.openEmotionTag)">
                开仓心态：{{ trip.openEmotionTag || '未标记' }}
              </span>
            </div>
            <div class="font-mono text-lg font-bold text-emerald-400">{{ fmtMoney(trip.pnl) }}</div>
          </div>
          <div class="mt-2 text-xs text-slate-400">
            买入：{{ trip.buyTime }} ｜ 卖出：{{ trip.sellTime }}
          </div>
          <div class="mt-3 grid grid-cols-1 gap-3 lg:grid-cols-2">
            <div class="rounded-md border border-slate-800 bg-slate-950/60 p-3 text-xs">
              <div class="mb-1 text-slate-500">当时的买入逻辑（Thesis）</div>
              <div class="text-slate-200">{{ trip.thesis || '（未记录买入逻辑，点击右侧或下方补充）' }}</div>
            </div>
            <div class="flex flex-col rounded-md border border-slate-800 bg-slate-950/60 p-3 text-xs">
              <div class="mb-1 text-slate-400">事后复盘（哪里做错了？下次如何避免？）</div>
              <textarea
                v-model="reviewDrafts[trip.openEntryId]"
                rows="2"
                placeholder="例如：在放量跌破均线时情绪化追高，未等回踩确认……"
                class="w-full rounded bg-slate-900 p-2 text-slate-200 outline-none ring-1 ring-slate-700 focus:ring-sky-500"
              />
              <div class="mt-2 flex justify-end">
                <button class="rounded bg-sky-500/20 px-3 py-1 text-sky-300 hover:bg-sky-500/30" @click="handleSaveReview(trip)">
                  保存复盘
                </button>
              </div>
            </div>
          </div>
        </div>
        <div v-if="!stats?.losingRoundTrips?.length" class="py-14 text-center text-xs text-slate-500">
          当前没有已闭合的亏损回合。做完交易后点击右上角“同步模拟盘成交”或手动补录买卖记录即可自动生成错题配对。
        </div>
      </div>

      <!-- 全部原始记录 -->
      <div v-else-if="activeTab === 'all'" class="max-h-[520px] overflow-auto">
        <table class="w-full text-left text-xs">
          <thead class="sticky top-0 bg-[#101724] text-slate-400">
            <tr>
              <th class="px-4 py-2.5">日期</th>
              <th class="px-3 py-2.5">标的</th>
              <th class="px-3 py-2.5">方向</th>
              <th class="px-3 py-2.5 text-right">价格</th>
              <th class="px-3 py-2.5 text-right">数量</th>
              <th class="px-3 py-2.5">情绪标签</th>
              <th class="px-3 py-2.5">买入/交易逻辑</th>
              <th class="px-4 py-2.5 text-right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="e in filteredEntries" :key="e.id" class="border-t border-slate-800/70 hover:bg-slate-800/30">
              <td class="px-4 py-2 font-mono text-slate-400">{{ e.tradeDate }}</td>
              <td class="px-3 py-2 font-mono text-slate-200">{{ e.symbol }}</td>
              <td class="px-3 py-2 font-semibold" :class="e.direction === 'BUY' ? 'text-rose-400' : 'text-emerald-400'">
                {{ e.direction === 'BUY' ? '买' : '卖' }}
              </td>
              <td class="px-3 py-2 text-right font-mono text-slate-100">{{ toNum(e.price) }}</td>
              <td class="px-3 py-2 text-right font-mono text-slate-300">{{ e.qty }}</td>
              <td class="px-3 py-2">
                <select
                  :value="e.emotionTag || '未标记'"
                  class="rounded border border-slate-700 bg-slate-900 px-1.5 py-1 text-xs text-slate-200 outline-none"
                  @change="quickChangeTag(e, ($event.target as HTMLSelectElement).value)"
                >
                  <option v-for="t in tagOptions" :key="t" :value="t">{{ t }}</option>
                </select>
              </td>
              <td class="max-w-xs truncate px-3 py-2 text-slate-400" :title="e.thesis || ''">{{ e.thesis || '--' }}</td>
              <td class="px-4 py-2 text-right">
                <button class="mr-2 rounded bg-slate-700 px-2 py-1 text-slate-200 hover:bg-slate-600" @click="openEdit(e)">编辑</button>
                <button class="rounded bg-rose-500/15 px-2 py-1 text-rose-300 hover:bg-rose-500/25" @click="handleDelete(e.id)">删除</button>
              </td>
            </tr>
            <tr v-if="!filteredEntries.length">
              <td colspan="8" class="py-12 text-center text-slate-500">暂无错题记录</td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- 全部平仓回合 -->
      <div v-else class="max-h-[520px] overflow-auto">
        <table class="w-full text-left text-xs">
          <thead class="sticky top-0 bg-[#101724] text-slate-400">
            <tr>
              <th class="px-4 py-2.5">标的</th>
              <th class="px-3 py-2.5">买入时间 / 卖出时间</th>
              <th class="px-3 py-2.5 text-right">买卖价</th>
              <th class="px-3 py-2.5 text-right">数量</th>
              <th class="px-3 py-2.5">开仓标签</th>
              <th class="px-4 py-2.5 text-right">净盈亏</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(t, i) in stats?.recentRoundTrips || []" :key="i" class="border-t border-slate-800/70 hover:bg-slate-800/30">
              <td class="px-4 py-2 font-mono text-slate-200">{{ t.symbol }}</td>
              <td class="px-3 py-2 font-mono text-[11px] text-slate-400">{{ t.buyTime }} → {{ t.sellTime }}</td>
              <td class="px-3 py-2 text-right font-mono text-slate-300">{{ toNum(t.buyPrice) }} → {{ toNum(t.sellPrice) }}</td>
              <td class="px-3 py-2 text-right font-mono text-slate-300">{{ t.qty }}</td>
              <td class="px-3 py-2"><span class="rounded-full border px-2 py-0.5 text-[11px]" :class="tagBadgeClass(t.openEmotionTag)">{{ t.openEmotionTag }}</span></td>
              <td class="px-4 py-2 text-right font-mono font-semibold" :class="changeClass(toNum(t.pnl), market.upIsRed)">{{ fmtMoney(t.pnl) }}</td>
            </tr>
            <tr v-if="!stats?.recentRoundTrips?.length">
              <td colspan="6" class="py-12 text-center text-slate-500">暂无闭合交易回合</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 录入 / 编辑弹窗 -->
    <div v-if="editorVisible" class="fixed inset-0 z-50 flex items-center justify-center bg-black/60 p-4 backdrop-blur-sm" @click.self="editorVisible = false">
      <div class="tf-card w-full max-w-lg p-5 shadow-2xl">
        <div class="mb-4 flex items-center justify-between">
          <h3 class="text-base font-bold text-white">{{ editingId !== null ? '编辑错题记录 #' + editingId : '手动补录交易记录' }}</h3>
          <button class="text-slate-400 hover:text-white" @click="editorVisible = false">✕</button>
        </div>
        <div class="space-y-3 text-xs">
          <div class="grid grid-cols-2 gap-3">
            <div>
              <label class="mb-1 block text-slate-400">标的</label>
              <select v-model="form.symbol" :disabled="editingId !== null" class="w-full rounded border border-slate-700 bg-slate-900 px-2.5 py-2 text-slate-100">
                <option v-for="ins in market.instruments" :key="ins.symbol" :value="ins.symbol">{{ ins.symbol }} {{ ins.name }}</option>
                <option v-if="!market.instrumentBySymbol(form.symbol)" :value="form.symbol">{{ form.symbol }}</option>
              </select>
            </div>
            <div>
              <label class="mb-1 block text-slate-400">方向</label>
              <div class="grid grid-cols-2 gap-1.5">
                <button class="rounded py-1.5 font-bold" :class="form.direction === 'BUY' ? 'bg-rose-500 text-white' : 'bg-slate-800 text-slate-400'" @click="form.direction = 'BUY'">买入</button>
                <button class="rounded py-1.5 font-bold" :class="form.direction === 'SELL' ? 'bg-emerald-500 text-slate-950' : 'bg-slate-800 text-slate-400'" @click="form.direction = 'SELL'">卖出</button>
              </div>
            </div>
          </div>
          <div class="grid grid-cols-3 gap-3">
            <div>
              <label class="mb-1 block text-slate-400">价格</label>
              <input v-model.number="form.price" type="number" step="any" class="w-full rounded border border-slate-700 bg-slate-900 px-2 py-1.5 font-mono text-slate-100" />
            </div>
            <div>
              <label class="mb-1 block text-slate-400">数量</label>
              <input v-model.number="form.qty" type="number" class="w-full rounded border border-slate-700 bg-slate-900 px-2 py-1.5 font-mono text-slate-100" />
            </div>
            <div>
              <label class="mb-1 block text-slate-400">日期</label>
              <input v-model="form.tradeDate" type="date" class="w-full rounded border border-slate-700 bg-slate-900 px-2 py-1.5 text-slate-100" />
            </div>
          </div>
          <div>
            <label class="mb-1 block text-slate-400">情绪标签（买入标签用于归因统计）</label>
            <div class="flex flex-wrap gap-1.5">
              <button
                v-for="t in defaultTags"
                :key="t"
                class="rounded-full border px-2.5 py-1 transition"
                :class="form.emotionTag === t ? tagBadgeClass(t) + ' ring-1 ring-sky-400' : 'border-slate-700 bg-slate-900 text-slate-400'"
                @click="form.emotionTag = t"
              >
                {{ t }}
              </button>
            </div>
          </div>
          <div>
            <label class="mb-1 block text-slate-400">交易逻辑 / 买入理由</label>
            <textarea v-model="form.thesis" rows="2" class="w-full rounded border border-slate-700 bg-slate-900 p-2 text-slate-100 outline-none" />
          </div>
          <div>
            <label class="mb-1 block text-slate-400">事后复盘备注</label>
            <textarea v-model="form.reviewNote" rows="2" class="w-full rounded border border-slate-700 bg-slate-900 p-2 text-slate-100 outline-none" />
          </div>
        </div>
        <div class="mt-5 flex justify-end gap-2 text-xs">
          <button class="rounded bg-slate-700 px-4 py-2 text-slate-200" @click="editorVisible = false">取消</button>
          <button class="rounded bg-sky-500 px-4 py-2 font-bold text-slate-950 disabled:opacity-50" :disabled="saving" @click="handleSaveForm">
            {{ saving ? '保存中...' : '保存记录' }}
          </button>
        </div>
      </div>
    </div>

    <!-- 日报预览弹窗 -->
    <div v-if="reportVisible" class="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4 backdrop-blur-sm" @click.self="reportVisible = false">
      <div class="tf-card flex max-h-[92vh] w-full max-w-5xl flex-col overflow-hidden shadow-2xl">
        <div class="flex flex-wrap items-center justify-between gap-2 border-b border-tf-border px-5 py-3">
          <div class="flex items-center gap-2 text-xs">
            <span class="text-sm font-bold text-white">收盘 Markdown 复盘日报</span>
            <input v-model="reportDate" type="date" class="rounded border border-slate-700 bg-slate-900 px-2 py-1 text-slate-100" @change="loadReport" />
            <button class="rounded bg-slate-800 px-2.5 py-1 text-slate-200 hover:bg-slate-700" @click="loadReport">重新生成</button>
          </div>
          <div class="flex items-center gap-2 text-xs">
            <button class="rounded bg-sky-500/20 px-3 py-1.5 text-sky-300 hover:bg-sky-500/30" @click="handleSaveReportToServer">保存到服务器</button>
            <button class="rounded bg-emerald-500/20 px-3 py-1.5 text-emerald-300 hover:bg-emerald-500/30" @click="handleDownloadReport">下载 .md 文件</button>
            <button class="rounded bg-slate-700 px-3 py-1.5 text-slate-200" @click="reportVisible = false">关闭</button>
          </div>
        </div>
        <div v-if="savedReportPath" class="bg-emerald-500/10 px-5 py-1.5 text-xs text-emerald-300">
          已保存至服务器文件：{{ savedReportPath }}
        </div>
        <div class="flex-1 overflow-auto px-6 py-4" v-html="reportHtml" />
      </div>
    </div>
  </div>
</template>
