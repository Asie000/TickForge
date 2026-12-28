<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { dispose, init, OverlayMode, registerOverlay, type Chart, type KLineData } from 'klinecharts'
import { getBars, getTrades } from '@/api/market'
import { bucketTimestamp, priceDigits, toNum, parseDbTime } from '@/utils/format'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import type { QuoteView } from '@/types'

const props = defineProps<{
  symbol: string
  quote: QuoteView | null
}>()

const market = useMarketStore()
const trading = useTradingStore()

type IntervalKey = '1m' | '5m' | '1d'
type SubIndicator = 'MACD' | 'RSI' | 'KDJ' | ''

const interval = ref<IntervalKey>('5m')
const subIndicator = ref<SubIndicator>('MACD')
const showMarks = ref(true)
const loading = ref(false)
const barCount = ref(0)
const containerRef = ref<HTMLElement | null>(null)

let chart: Chart | null = null
let volPaneId: string | null = null
let subPaneId: string | null = null
let resizeObserver: ResizeObserver | null = null
let lastLiveUpdateMs = 0
let liveTimer: number | null = null
let overlayRegistered = false

function ensureOverlayTemplate() {
  if (overlayRegistered) return
  overlayRegistered = true
  registerOverlay({
    name: 'tradeMarkDot',
    totalStep: 1,
    mode: OverlayMode.Normal,
    createPointFigures: ({ coordinates, overlay }: any) => {
      const c = coordinates[0]
      if (!c || c.x === undefined || c.y === undefined) return []
      const ext = (overlay.extendData || {}) as { side?: string; upIsRed?: boolean }
      const isBuy = ext.side === 'BUY'
      const upRed = ext.upIsRed !== false
      const color = isBuy ? (upRed ? '#f43f5e' : '#10b981') : upRed ? '#10b981' : '#f43f5e'
      const yOffset = isBuy ? 14 : -14
      return [
        {
          type: 'circle',
          attrs: { x: c.x, y: c.y, r: 8 },
          styles: { style: 'fill', color },
          ignoreEvent: true,
        },
        {
          type: 'text',
          attrs: { x: c.x, y: c.y, text: isBuy ? 'B' : 'S', align: 'center', baseline: 'middle' },
          styles: { style: 'fill', color: '#ffffff', size: 10, weight: 'bold', backgroundColor: 'transparent', borderSize: 0 },
          ignoreEvent: true,
        },
        {
          type: 'line',
          attrs: { coordinates: [{ x: c.x, y: c.y }, { x: c.x, y: c.y + yOffset * 1.5 }] },
          styles: { style: 'dashed', size: 1, color },
          ignoreEvent: true,
        },
      ]
    },
  } as any)
}

function applyChartStyles() {
  if (!chart) return
  const upColor = market.upIsRed ? '#f43f5e' : '#10b981'
  const downColor = market.upIsRed ? '#10b981' : '#f43f5e'
  chart.setStyles({
    grid: {
      horizontal: { color: '#1e293b' },
      vertical: { color: '#1e293b' },
    },
    candle: {
      bar: {
        upColor,
        downColor,
        noChangeColor: '#94a3b8',
        upBorderColor: upColor,
        downBorderColor: downColor,
        noChangeBorderColor: '#94a3b8',
      },
      tooltip: {
        showRule: 'always',
        labels: ['时间', '开', '收', '高', '低', '量'],
        text: { color: '#cbd5e1', size: 11 },
      },
      priceMark: {
        last: { line: { color: '#64748b' }, text: { color: '#e2e8f0' } },
      },
    },
    indicator: {
      tooltip: { text: { color: '#cbd5e1' } },
    },
    xAxis: { axisLine: { color: '#334155' }, tickText: { color: '#94a3b8' } },
    yAxis: { axisLine: { color: '#334155' }, tickText: { color: '#94a3b8' } },
    crosshair: {
      horizontal: { line: { color: '#64748b' }, text: { backgroundColor: '#334155' } },
      vertical: { line: { color: '#64748b' }, text: { backgroundColor: '#334155' } },
    },
    separator: { color: '#1e293b' },
  } as any)
}

function createIndicators() {
  if (!chart) return
  chart.createIndicator('MA', true, { id: 'candle_pane' })
  volPaneId = chart.createIndicator('VOL', false, { height: 80 }) || null
  rebuildSubIndicator()
}

function rebuildSubIndicator() {
  if (!chart) return
  if (subPaneId) {
    chart.removeIndicator(subPaneId)
    subPaneId = null
  }
  if (subIndicator.value) {
    subPaneId = chart.createIndicator(subIndicator.value, false, { height: 105 }) || null
  }
}

function toKlineData(list: any[]): KLineData[] {
  return list.map((b) => ({
    timestamp: Number(b.timestamp),
    open: Number(b.open),
    high: Number(b.high),
    low: Number(b.low),
    close: Number(b.close),
    volume: Number(b.volume),
  }))
}

let loadToken = 0

async function loadHistory(resetBars = true) {
  if (!chart) return
  const currentToken = ++loadToken
  loading.value = true
  try {
    const raw = await getBars(props.symbol, interval.value, 300)
    if (currentToken !== loadToken) return // 标的或周期已切换，丢弃过期响应
    const list = toKlineData(raw)
    const ins = market.instrumentBySymbol(props.symbol)
    chart.setPriceVolumePrecision(priceDigits(ins?.tickSize, props.symbol.endsWith('.US') ? 'US' : ''), 0)
    if (list.length > 0) {
      chart.applyNewData(list, false)
      chart.scrollToRealTime()
      barCount.value = list.length
    } else if (resetBars) {
      barCount.value = 0
    }
    await renderTradeMarks()
    // 冷启动时后端历史预灌可能尚未完成（只拿到 0~1 根实时柱），延时重拉直到历史补齐
    if (list.length <= 1 && currentToken === loadToken) {
      window.setTimeout(() => {
        if (currentToken === loadToken) loadHistory(false)
      }, 2000)
    }
  } catch (e) {
    console.warn('[TickForge] K线历史拉取失败，稍后重试', e)
    if (currentToken === loadToken) {
      window.setTimeout(() => {
        if (currentToken === loadToken) loadHistory(false)
      }, 2500)
    }
  } finally {
    loading.value = false
  }
}

function findNearestBarIndex(data: KLineData[], ts: number): number {
  if (!data.length) return -1
  let lo = 0
  let hi = data.length - 1
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1
    if (data[mid].timestamp <= ts) lo = mid
    else hi = mid - 1
  }
  return lo
}

async function renderTradeMarks() {
  if (!chart) return
  chart.removeOverlay({ groupId: 'trade-marks' })
  if (!showMarks.value) return
  try {
    const trades = await getTrades(props.symbol, 120)
    const data = chart.getDataList()
    if (!data.length || !trades.length) return
    const overlays: any[] = []
    const seen = new Set<string>()
    for (const t of trades) {
      const ts = parseDbTime(t.executed_at)
      const bucket = bucketTimestamp(ts, interval.value, props.quote?.market || 'CN_A')
      const idx = findNearestBarIndex(data, bucket)
      if (idx < 0) continue
      const isBuy = t.buy_order_id > 0
      const isSell = t.sell_order_id > 0
      // 过滤双边互撮以外的情况；两个方向按订单归属判断
      const side = isBuy && isSell ? 'BUY' : isBuy ? 'BUY' : isSell ? 'SELL' : ''
      if (!side) continue
      const key = `${data[idx].timestamp}_${side}`
      if (seen.has(key)) continue // 同一根 K 线同方向合并一个标记，避免重叠糊成一团
      seen.add(key)
      overlays.push({
        name: 'tradeMarkDot',
        groupId: 'trade-marks',
        paneId: 'candle_pane',
        points: [{ dataIndex: idx, timestamp: data[idx].timestamp, value: toNum(t.price) }],
        extendData: { side, upIsRed: market.upIsRed },
      })
    }
    if (overlays.length) chart.createOverlay(overlays)
  } catch {
    // 标记非核心路径，失败静默
  }
}

function applyLiveQuote(q: QuoteView) {
  if (!chart) return
  if (!q.last) return
  const close = toNum(q.last)
  if (close <= 0) return
  const ts = q.timestampMs || Date.now()
  const bucket = bucketTimestamp(ts, interval.value, q.market || 'CN_A')
  const data = chart.getDataList()
  if (!data.length) {
    // 历史尚未预灌完成时先放一根活 K 线，等接口返回后再覆盖
    const seed: KLineData = {
      timestamp: bucket,
      open: close,
      high: close,
      low: close,
      close,
      volume: 0,
    }
    chart.updateData(seed)
    barCount.value = 1
    return
  }
  const lastBar = data[data.length - 1]
  if (bucket > lastBar.timestamp) {
    const nextBar: KLineData = { timestamp: bucket, open: close, high: close, low: close, close, volume: 0 }
    chart.updateData(nextBar)
    barCount.value = data.length + 1
  } else if (bucket === lastBar.timestamp) {
    chart.updateData({
      ...lastBar,
      high: Math.max(lastBar.high, close),
      low: Math.min(lastBar.low, close),
      close,
    })
  }
}

watch(
  () => props.quote,
  (q) => {
    if (!q) return
    const now = Date.now()
    if (now - lastLiveUpdateMs >= 450) {
      lastLiveUpdateMs = now
      applyLiveQuote(q)
    } else if (liveTimer === null) {
      liveTimer = window.setTimeout(() => {
        liveTimer = null
        lastLiveUpdateMs = Date.now()
        if (props.quote) applyLiveQuote(props.quote)
      }, 450)
    }
  },
)

watch(interval, () => loadHistory())
watch(subIndicator, () => rebuildSubIndicator())
watch(showMarks, () => renderTradeMarks())
watch(() => market.upIsRed, () => {
  applyChartStyles()
  renderTradeMarks()
})
watch(() => props.symbol, async () => {
  lastLiveUpdateMs = 0
  await loadHistory()
  // 切标的后拉一次最新盘口/价快照作为起点
  if (props.quote) applyLiveQuote(props.quote)
})

const unsubscribeTradeMarks = trading.onUserTrade((symbol) => {
  if (symbol === props.symbol) {
    window.setTimeout(() => renderTradeMarks(), 600)
  }
})

onMounted(() => {
  if (!containerRef.value) return
  ensureOverlayTemplate()
  chart = init(containerRef.value, { locale: 'zh-CN', timezone: 'Asia/Shanghai' })
  if (chart) {
    applyChartStyles()
    createIndicators()
    loadHistory()
  }
  resizeObserver = new ResizeObserver(() => {
    chart?.resize()
  })
  resizeObserver.observe(containerRef.value)
})

onBeforeUnmount(() => {
  unsubscribeTradeMarks()
  resizeObserver?.disconnect()
  if (liveTimer !== null) window.clearTimeout(liveTimer)
  if (containerRef.value) dispose(containerRef.value)
  chart = null
})

const intervalTabs: Array<{ key: IntervalKey; label: string }> = [
  { key: '1m', label: '1分' },
  { key: '5m', label: '5分' },
  { key: '1d', label: '日线' },
]
const subTabs: SubIndicator[] = ['MACD', 'RSI', 'KDJ', '']
const marketColor = computed(() => (market.upIsRed ? 'text-rose-400' : 'text-emerald-400'))
</script>

<template>
  <div class="tf-card flex flex-col overflow-hidden">
    <div class="flex flex-wrap items-center justify-between gap-2 border-b border-tf-border px-3 py-2">
      <div class="flex items-center gap-1">
        <button
          v-for="t in intervalTabs"
          :key="t.key"
          class="rounded-md px-3 py-1 text-xs font-medium transition"
          :class="interval === t.key ? 'bg-sky-500/20 text-sky-300' : 'text-slate-400 hover:bg-slate-800 hover:text-slate-200'"
          @click="interval = t.key"
        >
          {{ t.label }}
        </button>
        <span class="mx-2 h-4 w-px bg-slate-700" />
        <button
          v-for="s in subTabs"
          :key="s || 'none'"
          class="rounded px-2 py-1 text-xs transition"
          :class="subIndicator === s ? 'bg-slate-700 text-slate-100' : 'text-slate-500 hover:text-slate-300'"
          @click="subIndicator = s"
        >
          {{ s || '无副图' }}
        </button>
      </div>
      <div class="flex items-center gap-3 text-xs text-slate-400">
        <span v-if="loading" class="text-sky-400">加载 K 线...</span>
        <span v-else class="font-mono text-[11px]">{{ barCount }} 根</span>
        <label class="flex cursor-pointer items-center gap-1.5 select-none" title="在 K 线上标出模拟盘成交买卖点（B 买 S 卖）">
          <input v-model="showMarks" type="checkbox" class="accent-sky-500" />
          买卖点
        </label>
      </div>
    </div>
    <div class="relative">
      <div ref="containerRef" class="h-[460px] w-full xl:h-[500px]" />
      <div v-if="!barCount && !loading" class="pointer-events-none absolute inset-0 flex items-center justify-center text-xs text-slate-500">
        正在拉取历史 K 线并等待实时行情合成...
      </div>
    </div>
  </div>
</template>
