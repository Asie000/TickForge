<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import * as echarts from 'echarts'
import { dispose, init, OverlayMode, registerOverlay, type Chart, type KLineData } from 'klinecharts'
import {
  deleteBacktestRun,
  getBacktestRunDetail,
  getBacktestRuns,
  getStrategies,
  optimizeBacktest,
  runBacktest,
  type BacktestResult,
  type BacktestRunRow,
  type OptimizeItem,
  type ParamSpec,
  type StrategyMeta,
} from '@/api/backtest'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import { changeClass, fmtMoney, priceDigits, toNum } from '@/utils/format'

const market = useMarketStore()
const trading = useTradingStore()

const strategies = ref<StrategyMeta[]>([])
const selectedStrategyName = ref('MA_CROSS')
const selectedSymbol = ref('600519.SH')
const interval = ref('1d')
const paramValues = ref<Record<string, any>>({})
const startDate = ref('')
const endDate = ref('')
const initialCapital = ref(1_000_000)

const running = ref(false)
const optimizing = ref(false)
const errorMsg = ref('')
const result = ref<BacktestResult | null>(null)
const optimizeItems = ref<OptimizeItem[]>([])
const recentRuns = ref<BacktestRunRow[]>([])
const showMarks = ref(true)
const klineBarCount = ref(0)

const equityChartRef = ref<HTMLElement | null>(null)
const klineChartRef = ref<HTMLElement | null>(null)
let equityChart: echarts.ECharts | null = null
let klineChart: Chart | null = null
let resizeObserver: ResizeObserver | null = null
const observedEls = new WeakSet<HTMLElement>()
let overlayRegistered = false

function observeEl(el: HTMLElement | null) {
  if (!el || !resizeObserver || observedEls.has(el)) return
  resizeObserver.observe(el)
  observedEls.add(el)
}

const currentStrategyMeta = computed(() =>
  strategies.value.find((s) => s.name === selectedStrategyName.value),
)
const selectedInstrument = computed(() => market.instrumentBySymbol(selectedSymbol.value))
const currencyLabel = computed(() => selectedInstrument.value?.currency || 'CNY')

function defaultParamsFor(meta: StrategyMeta | undefined): Record<string, any> {
  const out: Record<string, any> = {}
  if (!meta) return out
  for (const spec of meta.paramSpecs) out[spec.key] = spec.defaultValue
  return out
}

async function onStrategyChange() {
  paramValues.value = defaultParamsFor(currentStrategyMeta.value)
}

function setDatePreset(kind: '1y' | '3y' | 'all') {
  if (kind === 'all') {
    startDate.value = ''
    endDate.value = ''
    return
  }
  const now = new Date()
  endDate.value = now.toISOString().slice(0, 10)
  const yearsAgo = new Date(now)
  yearsAgo.setFullYear(now.getFullYear() - (kind === '1y' ? 1 : 3))
  startDate.value = yearsAgo.toISOString().slice(0, 10)
}

function buildOptimizeGrid(): Record<string, any[]> {
  const name = selectedStrategyName.value
  if (name === 'MA_CROSS') {
    return { shortPeriod: [3, 5, 8, 10], longPeriod: [15, 20, 30, 60] }
  }
  if (name === 'RSI_REVERSAL') {
    return { period: [6, 14, 21], oversold: [20, 30], overbought: [70, 80] }
  }
  // 通用：对前两个数值参数做缩放采样
  const grid: Record<string, any[]> = {}
  let count = 0
  for (const spec of currentStrategyMeta.value?.paramSpecs || []) {
    if (spec.type === 'int' || spec.type === 'double') {
      const base = Number(spec.defaultValue)
      grid[spec.key] = Array.from(new Set([0.5, 1, 1.5, 2].map((m) =>
        spec.type === 'int' ? Math.max(2, Math.round(base * m)) : Number((base * m).toFixed(2)),
      )))
      count++
      if (count >= 2) break
    }
  }
  return grid
}

async function handleRun(customParams?: Record<string, any>) {
  if (running.value) return
  running.value = true
  errorMsg.value = ''
  try {
    if (customParams) paramValues.value = { ...customParams }
    const res = await runBacktest({
      symbol: selectedSymbol.value,
      interval: interval.value,
      strategy: selectedStrategyName.value,
      params: paramValues.value,
      startDate: startDate.value || null,
      endDate: endDate.value || null,
      initialCapital: initialCapital.value,
      strictLimitFill: true,
      slippageTicks: 0,
    })
    result.value = res
    // 回测汇总参数与表单同步（后端补齐了默认值）
    paramValues.value = { ...res.params }
    await loadRecentRuns()
    await nextTick()
    renderEquityChart()
    renderKlineChart()
  } catch (e: any) {
    errorMsg.value = e?.message || '回测运行失败'
  } finally {
    running.value = false
  }
}

async function handleOptimize() {
  if (optimizing.value) return
  optimizing.value = true
  errorMsg.value = ''
  try {
    const grid = buildOptimizeGrid()
    const list = await optimizeBacktest({
      symbol: selectedSymbol.value,
      interval: interval.value,
      strategy: selectedStrategyName.value,
      startDate: startDate.value || null,
      endDate: endDate.value || null,
      initialCapital: initialCapital.value,
      baseParams: paramValues.value,
      grid,
    })
    optimizeItems.value = list
    if (!list.length) trading.pushToast('info', '参数寻优完成', '没有有效参数组合，请检查周期大小关系')
    else trading.pushToast('success', '参数寻优完成', `并发完成 ${list.length} 组回测，点击表格行可应用最优参数`)
  } catch (e: any) {
    errorMsg.value = e?.message || '参数寻优失败'
  } finally {
    optimizing.value = false
  }
}

function applyOptimizeItem(item: OptimizeItem) {
  handleRun(item.params)
  window.scrollTo({ top: 0, behavior: 'smooth' })
}

async function removeHistoryRun(id: number) {
  try {
    await deleteBacktestRun(id)
    recentRuns.value = recentRuns.value.filter((x) => x.id !== id)
    if (result.value?.runId === id) result.value = null
  } catch (e: any) {
    errorMsg.value = e?.message || '删除回测记录失败'
  }
}

function exportBacktestTradesCsv() {
  if (!result.value?.trades?.length) return
  const headers = ['barTime', 'side', 'price', 'qty', 'fee', 'realizedPnl', 'reason']
  const esc = (v: any) => {
    const s = String(v ?? '')
    return /[",\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
  }
  const lines = [headers.join(',')]
  for (const t of result.value.trades as any[]) {
    lines.push(headers.map((h) => esc(t[h])).join(','))
  }
  const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `tickforge-bt-${result.value.summary.symbol}-${result.value.summary.strategy}.csv`
  document.body.appendChild(a)
  a.click()
  a.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}

async function loadRecentRuns() {
  try {
    recentRuns.value = await getBacktestRuns(12)
  } catch {
    // ignore
  }
}

async function loadHistoryRun(id: number) {
  running.value = true
  errorMsg.value = ''
  try {
    const res = await getBacktestRunDetail(id)
    result.value = res
    selectedSymbol.value = res.summary.symbol
    interval.value = res.summary.interval
    selectedStrategyName.value = res.summary.strategy
    paramValues.value = { ...res.params }
    await nextTick()
    renderEquityChart()
    renderKlineChart()
  } catch (e: any) {
    errorMsg.value = e?.message || '加载历史回测失败'
  } finally {
    running.value = false
  }
}

function renderEquityChart() {
  if (!equityChartRef.value || !result.value) return
  observeEl(equityChartRef.value)
  if (!equityChart) {
    equityChart = echarts.init(equityChartRef.value)
  }
  const curve = result.value.equityCurve
  const labels = curve.map((c) => c.barTime.slice(0, 16))
  const eqData = curve.map((c) => toNum(c.equity))
  const benchData = curve.map((c) => toNum(c.benchmark))
  const ddData = curve.map((c) => -Math.abs(toNum(c.drawdownPct)))

  equityChart.setOption(
    {
      backgroundColor: 'transparent',
      animation: false,
      legend: {
        top: 4,
        textStyle: { color: '#cbd5e1' },
        data: ['策略净值', '买入持有基准', '回撤(%)'],
      },
      tooltip: {
        trigger: 'axis',
        backgroundColor: '#111827',
        borderColor: '#334155',
        textStyle: { color: '#e2e8f0' },
        axisPointer: { type: 'cross', link: [{ xAxisIndex: 'all' }] },
      },
      axisPointer: { link: [{ xAxisIndex: 'all' }] },
      grid: [
        { left: 70, right: 30, top: 38, height: '56%' },
        { left: 70, right: 30, top: '74%', height: '17%' },
      ],
      xAxis: [
        {
          type: 'category',
          gridIndex: 0,
          data: labels,
          boundaryGap: false,
          axisLine: { lineStyle: { color: '#334155' } },
          axisLabel: { color: '#94a3b8', fontSize: 10 },
        },
        {
          type: 'category',
          gridIndex: 1,
          data: labels,
          boundaryGap: false,
          axisLine: { lineStyle: { color: '#334155' } },
          axisLabel: { show: false },
        },
      ],
      yAxis: [
        {
          scale: true,
          gridIndex: 0,
          splitLine: { lineStyle: { color: '#1e293b' } },
          axisLabel: { color: '#94a3b8', fontSize: 10, formatter: (v: number) => fmtMoney(v, 0) },
        },
        {
          scale: true,
          gridIndex: 1,
          splitLine: { show: false },
          axisLabel: { color: '#64748b', fontSize: 10, formatter: '{value}%' },
        },
      ],
      series: [
        {
          name: '策略净值',
          type: 'line',
          xAxisIndex: 0,
          yAxisIndex: 0,
          data: eqData,
          showSymbol: false,
          lineStyle: { width: 2, color: '#38bdf8' },
          itemStyle: { color: '#38bdf8' },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: 'rgba(56,189,248,0.25)' },
              { offset: 1, color: 'rgba(56,189,248,0.01)' },
            ]),
          },
        },
        {
          name: '买入持有基准',
          type: 'line',
          xAxisIndex: 0,
          yAxisIndex: 0,
          data: benchData,
          showSymbol: false,
          lineStyle: { width: 1.5, type: 'dashed', color: '#94a3b8' },
          itemStyle: { color: '#94a3b8' },
        },
        {
          name: '回撤(%)',
          type: 'line',
          xAxisIndex: 1,
          yAxisIndex: 1,
          data: ddData,
          showSymbol: false,
          lineStyle: { color: '#f59e0b', width: 1 },
          itemStyle: { color: '#f59e0b' },
          areaStyle: { color: 'rgba(245,158,11,0.25)' },
        },
      ],
    },
    true,
  )
}

function ensureBtOverlay() {
  if (overlayRegistered) return
  overlayRegistered = true
  registerOverlay({
    name: 'btTradeDot',
    totalStep: 1,
    mode: OverlayMode.Normal,
    createPointFigures: ({ coordinates, overlay }: any) => {
      const c = coordinates[0]
      if (!c || c.x === undefined || c.y === undefined) return []
      const ext = (overlay.extendData || {}) as { side?: string }
      const isBuy = ext.side === 'BUY'
      const color = isBuy ? '#f43f5e' : '#10b981'
      return [
        { type: 'circle', attrs: { x: c.x, y: c.y, r: 8 }, styles: { style: 'fill', color }, ignoreEvent: true },
        {
          type: 'text',
          attrs: { x: c.x, y: c.y, text: isBuy ? 'B' : 'S', align: 'center', baseline: 'middle' },
          styles: { style: 'fill', color: '#ffffff', size: 10, weight: 'bold', backgroundColor: 'transparent', borderSize: 0 },
          ignoreEvent: true,
        },
      ]
    },
  } as any)
}

function renderKlineChart() {
  if (!klineChartRef.value || !result.value) return
  observeEl(klineChartRef.value)
  ensureBtOverlay()
  if (!klineChart) {
    klineChart = init(klineChartRef.value, { locale: 'zh-CN', timezone: 'Asia/Shanghai' })
    if (klineChart) {
      klineChart.setStyles({
        grid: { horizontal: { color: '#1e293b' }, vertical: { color: '#1e293b' } },
        candle: {
          bar: { upColor: '#f43f5e', downColor: '#10b981', upBorderColor: '#f43f5e', downBorderColor: '#10b981' },
          tooltip: { text: { color: '#cbd5e1' } },
        },
        xAxis: { axisLine: { color: '#334155' }, tickText: { color: '#94a3b8' } },
        yAxis: { axisLine: { color: '#334155' }, tickText: { color: '#94a3b8' } },
        separator: { color: '#1e293b' },
      } as any)
      klineChart.createIndicator('MA', true, { id: 'candle_pane' })
      klineChart.createIndicator('VOL', false, { height: 65 })
    }
  }
  if (!klineChart) return
  const bars: KLineData[] = result.value.bars.map((b) => ({
    timestamp: b.timestampMs,
    open: toNum(b.open),
    high: toNum(b.high),
    low: toNum(b.low),
    close: toNum(b.close),
    volume: b.volume,
  }))
  const digits = priceDigits(selectedInstrument.value?.tickSize, selectedInstrument.value?.market)
  klineChart.setPriceVolumePrecision(digits, 0)
  klineChart.applyNewData(bars, false)
  klineChart.scrollToRealTime()
  klineBarCount.value = bars.length
  renderBacktestMarks()
}

function renderBacktestMarks() {
  if (!klineChart || !result.value) return
  klineChart.removeOverlay({ groupId: 'bt-marks' })
  if (!showMarks.value) return
  const data = klineChart.getDataList()
  if (!data.length) return
  const overlays: any[] = []
  for (const t of result.value.trades) {
    // 找 <= 成交时间戳的最后一根 K 线定位（日线 timestampMs 为开盘日 00:00，与 K 线 timestamp 精确一致）
    let idx = data.findIndex((b) => b.timestamp === t.timestampMs)
    if (idx < 0) {
      let lo = 0
      let hi = data.length - 1
      while (lo <= hi) {
        const mid = (lo + hi) >> 1
        if (data[mid].timestamp <= t.timestampMs) {
          idx = mid
          lo = mid + 1
        } else {
          hi = mid - 1
        }
      }
    }
    if (idx < 0) continue
    overlays.push({
      name: 'btTradeDot',
      groupId: 'bt-marks',
      paneId: 'candle_pane',
      points: [{ dataIndex: idx, timestamp: data[idx].timestamp, value: toNum(t.price) }],
      extendData: { side: t.side },
    })
  }
  if (overlays.length) klineChart.createOverlay(overlays)
}

import { watch } from 'vue'
watch(showMarks, () => renderBacktestMarks())

onMounted(async () => {
  if (!market.initialized) {
    market.boot().catch(() => {})
  }
  try {
    strategies.value = await getStrategies()
    paramValues.value = defaultParamsFor(currentStrategyMeta.value)
    await loadRecentRuns()
  } catch (e: any) {
    errorMsg.value = '无法连接回测服务：' + (e?.message || '')
  }
  resizeObserver = new ResizeObserver(() => {
    equityChart?.resize()
    klineChart?.resize()
  })
  if (equityChartRef.value) resizeObserver.observe(equityChartRef.value)
  if (klineChartRef.value) resizeObserver.observe(klineChartRef.value)
})

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  equityChart?.dispose()
  equityChart = null
  if (klineChartRef.value) dispose(klineChartRef.value)
  klineChart = null
})

function paramSummary(params: Record<string, any>) {
  return Object.entries(params)
    .filter(([k]) => k !== 'positionPct')
    .map(([k, v]) => `${k}=${v}`)
    .join(' ')
}
</script>

<template>
  <div class="mx-auto max-w-[1800px] p-4">
    <div class="mb-4 flex flex-wrap items-end justify-between gap-2">
      <div>
        <h1 class="text-xl font-bold text-white">QuantLog 策略回测实验室</h1>
        <p class="mt-1 text-xs text-slate-400">
          复用生产 MarketRule / OrderBook / 账本模型 · 信号 T 根收盘产生、严格在 T+1 根开盘价撮合（零未来函数） · 默认防一字板不可成交
        </p>
      </div>
      <div v-if="errorMsg" class="rounded-lg border border-rose-500/40 bg-rose-950/60 px-3 py-2 text-xs text-rose-200">
        {{ errorMsg }}
      </div>
    </div>

    <div class="grid grid-cols-1 gap-4 xl:grid-cols-[320px_minmax(0,1fr)]">
      <!-- 左栏参数配置 -->
      <aside class="flex flex-col gap-3">
        <div class="tf-card p-4">
          <div class="mb-3 text-sm font-semibold text-slate-100">回测参数配置</div>

          <label class="mb-1 block text-xs text-slate-400">标的</label>
          <select v-model="selectedSymbol" class="mb-3 w-full rounded-md border border-slate-700 bg-slate-900 px-2.5 py-2 text-xs text-slate-100 outline-none focus:border-sky-500">
            <option v-for="ins in market.instruments" :key="ins.symbol" :value="ins.symbol">
              {{ ins.name }} ({{ ins.symbol }})
            </option>
          </select>

          <label class="mb-1 block text-xs text-slate-400">K 线周期</label>
          <div class="mb-1 grid grid-cols-3 gap-1.5">
            <button
              v-for="iv in [{ k: '1d', l: '日线' }, { k: '5m', l: '5 分钟' }, { k: '1m', l: '1 分钟' }]"
              :key="iv.k"
              class="rounded-md py-1.5 text-xs font-medium transition"
              :class="interval === iv.k ? 'bg-sky-500/20 text-sky-300 ring-1 ring-sky-500/40' : 'bg-slate-900 text-slate-400 hover:text-slate-200'"
              @click="interval = iv.k"
            >
              {{ iv.l }}
            </button>
          </div>
          <p v-if="interval !== '1d' && (selectedInstrument?.market === 'HK' || selectedInstrument?.market === 'US')" class="mb-3 text-[11px] text-amber-400/90">
            提示：港美股免费源无分钟历史，建议用日线回测（分钟线仅能用本地实时积累数据）。
          </p>
          <div v-else class="mb-3" />

          <label class="mb-1 block text-xs text-slate-400">策略插件</label>
          <select
            v-model="selectedStrategyName"
            class="mb-3 w-full rounded-md border border-slate-700 bg-slate-900 px-2.5 py-2 text-xs text-slate-100 outline-none focus:border-sky-500"
            @change="onStrategyChange"
          >
            <option v-for="s in strategies" :key="s.name" :value="s.name">{{ s.label }}</option>
          </select>

          <!-- 动态策略参数 -->
          <div v-for="spec in currentStrategyMeta?.paramSpecs || []" :key="spec.key" class="mb-3">
            <div class="mb-1 flex justify-between text-xs text-slate-400">
              <span>{{ spec.label }}</span>
              <span class="font-mono text-[10px] text-slate-500">{{ spec.key }}</span>
            </div>
            <select
              v-if="spec.type === 'select'"
              v-model="paramValues[spec.key]"
              class="w-full rounded-md border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-slate-100 outline-none"
            >
              <option v-for="opt in spec.options || []" :key="opt" :value="opt">{{ opt }}</option>
            </select>
            <input
              v-else
              v-model.number="paramValues[spec.key]"
              type="number"
              :min="spec.min"
              :max="spec.max"
              :step="spec.step"
              class="w-full rounded-md border border-slate-700 bg-slate-900 px-2.5 py-1.5 font-mono text-xs text-slate-100 outline-none focus:border-sky-500"
            />
          </div>

          <div class="mb-3 grid grid-cols-2 gap-2">
            <div>
              <label class="mb-1 block text-xs text-slate-400">开始日期</label>
              <input v-model="startDate" type="date" class="w-full rounded-md border border-slate-700 bg-slate-900 px-2 py-1.5 text-xs text-slate-100 outline-none" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-slate-400">结束日期</label>
              <input v-model="endDate" type="date" class="w-full rounded-md border border-slate-700 bg-slate-900 px-2 py-1.5 text-xs text-slate-100 outline-none" />
            </div>
          </div>
          <div class="mb-3 flex gap-1.5 text-[11px]">
            <button class="rounded bg-slate-800 px-2 py-1 text-slate-300 hover:bg-slate-700" @click="setDatePreset('1y')">近 1 年</button>
            <button class="rounded bg-slate-800 px-2 py-1 text-slate-300 hover:bg-slate-700" @click="setDatePreset('3y')">近 3 年</button>
            <button class="rounded bg-slate-800 px-2 py-1 text-slate-300 hover:bg-slate-700" @click="setDatePreset('all')">全部缓存</button>
          </div>

          <label class="mb-1 block text-xs text-slate-400">初始资金 ({{ currencyLabel }})</label>
          <input v-model.number="initialCapital" type="number" min="10000" step="10000" class="mb-4 w-full rounded-md border border-slate-700 bg-slate-900 px-2.5 py-2 font-mono text-xs text-slate-100 outline-none focus:border-sky-500" />

          <div class="grid grid-cols-2 gap-2">
            <button
              class="rounded-md bg-sky-500 py-2.5 text-xs font-bold text-slate-950 transition hover:bg-sky-400 disabled:opacity-50"
              :disabled="running || !strategies.length"
              @click="handleRun()"
            >
              {{ running ? '回测运行中...' : '▶ 运行回测' }}
            </button>
            <button
              class="rounded-md bg-indigo-500/90 py-2.5 text-xs font-bold text-white transition hover:bg-indigo-400 disabled:opacity-50"
              :disabled="optimizing || !strategies.length"
              title="使用 Java 21 虚拟线程并发执行多组参数网格搜索，按夏普比率排序"
              @click="handleOptimize"
            >
              {{ optimizing ? '寻优计算中...' : '⚡ 参数寻优' }}
            </button>
          </div>
        </div>

        <!-- 历史回测记录 -->
        <div class="tf-card p-3">
          <div class="mb-2 flex items-center justify-between">
            <span class="text-xs font-semibold text-slate-200">最近回测记录</span>
            <button class="text-[11px] text-sky-400 hover:text-sky-300" @click="loadRecentRuns">刷新</button>
          </div>
          <div class="space-y-1.5">
            <div
              v-for="r in recentRuns"
              :key="r.id"
              class="flex w-full items-center gap-1.5 rounded bg-slate-900/80 px-2.5 py-2 text-left text-xs transition hover:bg-slate-800"
              :class="result?.runId === r.id ? 'ring-1 ring-sky-500/60' : ''"
            >
              <button class="flex flex-1 items-center justify-between text-left" @click="loadHistoryRun(r.id)">
                <div>
                  <div class="font-medium text-slate-200">{{ r.symbol }} · {{ r.strategy_name }}</div>
                  <div class="mt-0.5 text-[10px] text-slate-500">{{ (r.start_date || '').slice(0, 10) }} ~ {{ (r.end_date || '').slice(0, 10) }} · {{ r.interval }}</div>
                </div>
                <div class="text-right font-mono">
                  <div :class="changeClass(toNum(r.total_return_pct), market.upIsRed)">
                    {{ toNum(r.total_return_pct) > 0 ? '+' : '' }}{{ Number(r.total_return_pct).toFixed(2) }}%
                  </div>
                  <div class="text-[10px] text-slate-500">夏普 {{ r.sharpe_ratio ? Number(r.sharpe_ratio).toFixed(2) : '--' }}</div>
                </div>
              </button>
              <button
                class="shrink-0 rounded px-1.5 py-1 text-[11px] text-slate-500 hover:bg-rose-500/20 hover:text-rose-300"
                title="删除该回测记录"
                @click.stop="removeHistoryRun(r.id)"
              >
                ×
              </button>
            </div>
            <div v-if="!recentRuns.length" class="py-4 text-center text-xs text-slate-500">尚无历史回测记录</div>
          </div>
        </div>
      </aside>

      <!-- 右栏结果展示 -->
      <section class="flex min-w-0 flex-col gap-4">
        <div v-if="!result" class="tf-card flex flex-col items-center justify-center py-20 text-center">
          <div class="text-lg font-semibold text-slate-200">准备开始策略回测</div>
          <p class="mt-2 max-w-md text-xs leading-relaxed text-slate-400">
            数据自动优先读取本地历史 K 线缓存（已预灌三年真实日线），不足时自动从腾讯拉取。
            每笔成交都真实计算整手约束、最低佣金、印花税与 T+1 锁仓。
          </p>
          <button
            class="mt-5 rounded-lg bg-sky-500 px-5 py-2.5 text-sm font-bold text-slate-950 hover:bg-sky-400"
            :disabled="running || !strategies.length"
            @click="handleRun()"
          >
            {{ running ? '运行中...' : '用默认双均线跑一次示例 →' }}
          </button>
        </div>

        <template v-else>
          <!-- 概要条 -->
          <div class="tf-card flex flex-wrap items-center justify-between gap-2 px-4 py-2.5 text-xs">
            <div class="flex flex-wrap items-center gap-3">
              <span class="font-semibold text-slate-100">{{ result.summary.strategyLabel }}</span>
              <span class="font-mono text-sky-300">{{ result.summary.symbol }}</span>
              <span class="rounded bg-slate-800 px-1.5 py-0.5 text-slate-300">{{ result.summary.interval }} · {{ result.summary.barsCount }} 根</span>
              <span class="text-slate-400">{{ result.summary.startDate }} ~ {{ result.summary.endDate }}</span>
            </div>
            <div class="text-slate-400">
              成交 <b class="text-slate-200">{{ result.summary.tradeCount }}</b> 笔
              <span v-if="result.summary.rejectedOrders > 0" class="ml-2 text-amber-400" title="因 T+1 锁仓、涨停无法买入或资金不足被拒绝/跳过的信号数">
                · 拦截 {{ result.summary.rejectedOrders }} 笔
              </span>
            </div>
          </div>

          <!-- 核心指标卡 -->
          <div class="grid grid-cols-2 gap-3 sm:grid-cols-4 2xl:grid-cols-8">
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">总收益率</div>
              <div class="mt-1.5 font-mono text-lg font-bold" :class="changeClass(toNum(result.summary.totalReturnPct), market.upIsRed)">
                {{ toNum(result.summary.totalReturnPct) > 0 ? '+' : '' }}{{ toNum(result.summary.totalReturnPct).toFixed(2) }}%
              </div>
              <div class="mt-1 text-[10px] text-slate-500">超额 {{ toNum(result.summary.excessReturnPct).toFixed(2) }}%</div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">年化收益率</div>
              <div class="mt-1.5 font-mono text-lg font-bold" :class="changeClass(toNum(result.summary.annualizedReturnPct), market.upIsRed)">
                {{ toNum(result.summary.annualizedReturnPct) > 0 ? '+' : '' }}{{ toNum(result.summary.annualizedReturnPct).toFixed(2) }}%
              </div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">基准(买入持有)</div>
              <div class="mt-1.5 font-mono text-lg font-bold" :class="changeClass(toNum(result.summary.benchmarkReturnPct), market.upIsRed)">
                {{ toNum(result.summary.benchmarkReturnPct).toFixed(2) }}%
              </div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">最大回撤</div>
              <div class="mt-1.5 font-mono text-lg font-bold text-amber-400">-{{ toNum(result.summary.maxDrawdownPct).toFixed(2) }}%</div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">夏普比率</div>
              <div class="mt-1.5 font-mono text-lg font-bold text-slate-100">
                {{ result.summary.sharpeRatio !== null ? toNum(result.summary.sharpeRatio).toFixed(2) : '--' }}
              </div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">平仓胜率</div>
              <div class="mt-1.5 font-mono text-lg font-bold text-slate-100">
                {{ result.summary.winRatePct !== null ? toNum(result.summary.winRatePct).toFixed(1) + '%' : '--' }}
              </div>
              <div class="mt-1 text-[10px] text-slate-500">平仓 {{ result.summary.closedTrades }} 笔</div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">盈亏比</div>
              <div class="mt-1.5 font-mono text-lg font-bold text-slate-100">
                {{ result.summary.profitLossRatio !== null ? toNum(result.summary.profitLossRatio).toFixed(2) : '--' }}
              </div>
            </div>
            <div class="tf-card p-3">
              <div class="text-[11px] text-slate-400">期末权益 ({{ result.summary.currency }})</div>
              <div class="mt-1.5 font-mono text-base font-bold text-slate-100">{{ fmtMoney(result.summary.finalEquity, 0) }}</div>
              <div class="mt-1 text-[10px] text-slate-500">初始 {{ fmtMoney(result.summary.initialCapital, 0) }}</div>
            </div>
          </div>

          <!-- 资金曲线 -->
          <div class="tf-card p-3">
            <div class="mb-1 flex items-center justify-between px-1">
              <span class="text-sm font-semibold text-slate-200">资金曲线与回撤</span>
              <span class="text-[11px] text-slate-500">蓝实线：策略净值 · 灰虚线：买入持有基准 · 下方橙区：回撤幅度</span>
            </div>
            <div ref="equityChartRef" class="h-[400px] w-full" />
          </div>

          <!-- 参数寻优结果 -->
          <div v-if="optimizeItems.length" class="tf-card overflow-hidden">
            <div class="flex items-center justify-between border-b border-tf-border px-4 py-2.5 text-xs">
              <span class="font-semibold text-slate-200">参数寻优排名（Java 21 虚拟线程并发计算 · 按夏普排序）</span>
              <button class="text-slate-400 hover:text-slate-200" @click="optimizeItems = []">收起</button>
            </div>
            <div class="max-h-64 overflow-auto">
              <table class="w-full text-left text-xs">
                <thead class="sticky top-0 bg-[#101724] text-slate-400">
                  <tr>
                    <th class="px-4 py-2">排名</th>
                    <th class="px-3 py-2">参数组合</th>
                    <th class="px-3 py-2 text-right">总收益率</th>
                    <th class="px-3 py-2 text-right">年化</th>
                    <th class="px-3 py-2 text-right">最大回撤</th>
                    <th class="px-3 py-2 text-right">夏普</th>
                    <th class="px-3 py-2 text-right">胜率</th>
                    <th class="px-4 py-2 text-right">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="(item, idx) in optimizeItems"
                    :key="idx"
                    class="border-t border-slate-800/70 hover:bg-slate-800/40"
                    :class="idx === 0 ? 'bg-sky-500/5' : ''"
                  >
                    <td class="px-4 py-2 font-mono">
                      <span v-if="idx < 3" class="inline-flex h-5 w-5 items-center justify-center rounded-full bg-amber-400/20 text-amber-300">{{ idx + 1 }}</span>
                      <span v-else class="text-slate-500">{{ idx + 1 }}</span>
                    </td>
                    <td class="px-3 py-2 font-mono text-slate-200">{{ paramSummary(item.params) }}</td>
                    <td class="px-3 py-2 text-right font-mono" :class="changeClass(toNum(item.summary.totalReturnPct), market.upIsRed)">
                      {{ toNum(item.summary.totalReturnPct).toFixed(2) }}%
                    </td>
                    <td class="px-3 py-2 text-right font-mono text-slate-300">{{ toNum(item.summary.annualizedReturnPct).toFixed(2) }}%</td>
                    <td class="px-3 py-2 text-right font-mono text-amber-300/90">-{{ toNum(item.summary.maxDrawdownPct).toFixed(2) }}%</td>
                    <td class="px-3 py-2 text-right font-mono text-slate-100">{{ item.summary.sharpeRatio ? toNum(item.summary.sharpeRatio).toFixed(2) : '--' }}</td>
                    <td class="px-3 py-2 text-right font-mono text-slate-300">{{ item.summary.winRatePct !== null ? toNum(item.summary.winRatePct).toFixed(0) + '%' : '--' }}</td>
                    <td class="px-4 py-2 text-right">
                      <button class="rounded bg-sky-500/15 px-2.5 py-1 text-sky-300 hover:bg-sky-500/25" @click="applyOptimizeItem(item)">
                        应用回测
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- K线买卖点回标 -->
          <div class="tf-card overflow-hidden">
            <div class="flex items-center justify-between border-b border-tf-border px-4 py-2.5">
              <span class="text-sm font-semibold text-slate-200">历史 K 线买卖点回标 ({{ klineBarCount }} 根)</span>
              <div class="flex items-center gap-3">
              <button
                v-if="result?.trades?.length"
                class="rounded border border-slate-700 px-2 py-0.5 text-[11px] text-slate-300 hover:border-sky-500/50 hover:text-sky-300"
                @click="exportBacktestTradesCsv"
              >
                导出交易 CSV
              </button>
              <label class="flex cursor-pointer items-center gap-1.5 text-xs text-slate-300">
                <input v-model="showMarks" type="checkbox" class="accent-sky-500" />
                显示买卖点 (B 买 / S 卖)
              </label>
              </div>
            </div>
            <div ref="klineChartRef" class="h-[380px] w-full" />
          </div>

          <!-- 成交明细 -->
          <div class="tf-card overflow-hidden">
            <div class="border-b border-tf-border px-4 py-2.5 text-sm font-semibold text-slate-200">回测成交明细 ({{ result.trades.length }})</div>
            <div class="max-h-72 overflow-auto">
              <table class="w-full text-left text-xs">
                <thead class="sticky top-0 bg-[#101724] text-slate-400">
                  <tr>
                    <th class="px-4 py-2">成交时间 (T+1)</th>
                    <th class="px-3 py-2">方向</th>
                    <th class="px-3 py-2 text-right">成交价</th>
                    <th class="px-3 py-2 text-right">数量</th>
                    <th class="px-3 py-2 text-right">手续费</th>
                    <th class="px-3 py-2 text-right">平仓已实现盈亏</th>
                    <th class="px-4 py-2">触发原因</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(t, i) in result.trades" :key="i" class="border-t border-slate-800/70 hover:bg-slate-800/30">
                    <td class="px-4 py-2 font-mono text-slate-300">{{ t.barTime }}</td>
                    <td class="px-3 py-2 font-semibold" :class="t.side === 'BUY' ? 'text-rose-400' : 'text-emerald-400'">
                      {{ t.side === 'BUY' ? '买入' : '卖出' }}
                    </td>
                    <td class="px-3 py-2 text-right font-mono text-slate-100">{{ toNum(t.price).toFixed(4).replace(/0+$/, '').replace(/\.$/, '') }}</td>
                    <td class="px-3 py-2 text-right font-mono text-slate-200">{{ t.qty }}</td>
                    <td class="px-3 py-2 text-right font-mono text-slate-400">{{ toNum(t.fee).toFixed(2) }}</td>
                    <td class="px-3 py-2 text-right font-mono" :class="t.realizedPnl !== null ? changeClass(toNum(t.realizedPnl), market.upIsRed) : 'text-slate-600'">
                      {{ t.realizedPnl !== null ? fmtMoney(t.realizedPnl) : '--' }}
                    </td>
                    <td class="px-4 py-2 text-slate-400">{{ t.reason }}</td>
                  </tr>
                  <tr v-if="!result.trades.length">
                    <td colspan="7" class="py-8 text-center text-slate-500">本次参数未触发任何可成交信号（部分信号可能因 T+1 或涨停被拦截）</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </template>
      </section>
    </div>
  </div>
</template>
