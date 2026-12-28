<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { InstrumentDto, OrderTypeCode, QuoteView, SideCode } from '@/types'
import { fmtMoney, fmtPrice, priceDigits, toNum } from '@/utils/format'
import { useTradingStore } from '@/stores/trading'

const props = defineProps<{
  symbol: string
  quote: QuoteView | null
  instrument: InstrumentDto | undefined
  prefill: { price: number; seq: number } | null
}>()

const emit = defineEmits<{ (e: 'submitted'): void }>()
const trading = useTradingStore()

const side = ref<SideCode>('BUY')
const orderType = ref<OrderTypeCode>('LIMIT')
const priceStr = ref('')
const qtyStr = ref('100')
const submitting = ref(false)

const lotSize = computed(() => props.instrument?.lotSize || 100)
const digits = computed(() => priceDigits(props.instrument?.tickSize, props.quote?.market))
const currency = computed(() => props.instrument?.currency || 'CNY')

const position = computed(() => trading.positionFor(props.symbol))

const cashAvailable = computed(() => {
  const b = trading.account?.balances.find((x) => x.currency === currency.value)
  return b ? toNum(b.available) : 0
})

const referencePrice = computed(() => {
  if (orderType.value === 'MARKET') {
    if (side.value === 'BUY' && props.quote?.asks?.length) return toNum(props.quote.asks[0].price) || toNum(props.quote?.last)
    if (side.value === 'SELL' && props.quote?.bids?.length) return toNum(props.quote.bids[0].price) || toNum(props.quote?.last)
  }
  const p = Number(priceStr.value)
  return Number.isFinite(p) && p > 0 ? p : toNum(props.quote?.last)
})

const qtyNum = computed(() => Math.floor(Number(qtyStr.value) || 0))

const maxBuyQty = computed(() => {
  const p = referencePrice.value
  if (p <= 0 || cashAvailable.value <= 0) return 0
  const estUnitCost = p * 1.003 // 给手续费留约 0.3% 缓冲
  const raw = Math.floor(cashAvailable.value / estUnitCost)
  return Math.floor(raw / lotSize.value) * lotSize.value
})

const maxSellQty = computed(() => position.value?.availableQty || 0)
const maxQty = computed(() => (side.value === 'BUY' ? maxBuyQty.value : maxSellQty.value))

const qtyError = computed(() => {
  if (qtyNum.value <= 0) return '请输入有效委托数量'
  if (side.value === 'BUY' && qtyNum.value % lotSize.value !== 0) {
    return `${props.instrument?.market === 'US' ? '美股' : ''}买入须按 ${lotSize.value} 的整数倍`
  }
  return ''
})

const orderTypeOptions: Array<{ key: OrderTypeCode; label: string; desc: string }> = [
  { key: 'LIMIT', label: '限价', desc: '指定价格挂单' },
  { key: 'MARKET', label: '市价', desc: '按对手盘口立即成交' },
  { key: 'IOC', label: 'IOC', desc: '立即成交剩余撤销' },
  { key: 'FOK', label: 'FOK', desc: '全成或全撤' },
]

// 预估费用（仅作前端提示，真实由后端规则与累计差额结算）
const estimatedFee = computed(() => {
  const amt = referencePrice.value * qtyNum.value
  if (amt <= 0) return 0
  const mkt = props.instrument?.market || 'CN_A'
  if (mkt === 'CN_A') {
    return Math.max(5, amt * 0.00025) + amt * 0.00001 + (side.value === 'SELL' ? amt * 0.0005 : 0)
  }
  if (mkt === 'CN_ETF') return Math.max(5, amt * 0.0002)
  if (mkt === 'HK') return Math.ceil(amt * 0.001) + amt * 0.0000835 + Math.max(3, amt * 0.0003)
  return Math.max(1, qtyNum.value * 0.005) + (side.value === 'SELL' ? amt * 0.0000207 : 0)
})

const priceRangeHint = computed(() => {
  const pc = toNum(props.quote?.prevClose)
  const mkt = props.instrument?.market
  if (mkt === 'HK' || mkt === 'US') return '无固定日涨跌停'
  if (pc <= 0) return '--'
  let ratio = 0.1
  if (props.symbol.startsWith('300') || props.symbol.startsWith('301') || props.symbol.startsWith('688') || props.symbol.startsWith('689')) ratio = 0.2
  if (mkt === 'CN_ETF' && props.symbol.startsWith('159')) ratio = 0.2
  const scale = mkt === 'CN_ETF' ? 1000 : 100
  const lo = Math.floor(((pc * (1 - ratio)) / (1 / scale))) / scale
  const hi = Math.floor(((pc * (1 + ratio)) / (1 / scale))) / scale
  return `${lo.toFixed(mkt === 'CN_ETF' ? 3 : 2)} ~ ${hi.toFixed(mkt === 'CN_ETF' ? 3 : 2)}`
})

function fillDefaultPrice() {
  if (!props.quote) return
  const ref = side.value === 'BUY'
    ? (props.quote.asks?.length ? toNum(props.quote.asks[0].price) : toNum(props.quote.last))
    : (props.quote.bids?.length ? toNum(props.quote.bids[0].price) : toNum(props.quote.last))
  if (ref > 0) priceStr.value = ref.toFixed(digits.value)
}

watch(() => props.prefill, (p) => {
  if (p && p.price > 0) {
    priceStr.value = p.price.toFixed(digits.value)
    if (orderType.value === 'MARKET') orderType.value = 'LIMIT'
  }
})

watch(() => props.symbol, () => {
  fillDefaultPrice()
  qtyStr.value = String(lotSize.value)
  orderType.value = 'LIMIT'
})

// 首次进入页面时外部行情可能比组件晚到，quote 首次就绪时自动填一次默认对手价
watch(() => props.quote, (q) => {
  if (q && (!priceStr.value || Number(priceStr.value) <= 0)) {
    fillDefaultPrice()
  }
}, { immediate: true })

watch(orderType, (t) => {
  if (t === 'LIMIT' && !priceStr.value) fillDefaultPrice()
})

watch(lotSize, () => {
  qtyStr.value = String(lotSize.value)
}, { immediate: true })

function stepPrice(dir: number) {
  const tick = toNum(props.instrument?.tickSize) || 0.01
  const cur = Number(priceStr.value) || toNum(props.quote?.last)
  priceStr.value = Math.max(tick, cur + dir * tick).toFixed(digits.value)
}

function setRatio(r: number) {
  if (maxQty.value <= 0) {
    qtyStr.value = '0'
    return
  }
  if (r === 1) {
    qtyStr.value = String(side.value === 'SELL' ? maxQty.value : Math.floor(maxQty.value / lotSize.value) * lotSize.value)
  } else {
    qtyStr.value = String(Math.max(0, Math.floor((maxQty.value * r) / lotSize.value) * lotSize.value))
  }
}

async function handleSubmit() {
  if (submitting.value || qtyError.value) return
  submitting.value = true
  try {
    await trading.placeOrder({
      symbol: props.symbol,
      side: side.value,
      orderType: orderType.value,
      price: orderType.value === 'MARKET' ? null : Number(priceStr.value),
      qty: qtyNum.value,
    })
    emit('submitted')
  } catch {
    // toast 已由 store 统一处理
  } finally {
    submitting.value = false
  }
}

function fmtCcy(v: number) {
  return `${currency.value === 'CNY' ? '¥' : currency.value === 'HKD' ? 'HK$' : '$'}${fmtMoney(v)}`
}
</script>

<template>
  <div class="tf-card p-3">
    <!-- 买卖切换 -->
    <div class="mb-3 grid grid-cols-2 gap-2">
      <button
        class="rounded-md py-2 text-sm font-bold transition"
        :class="side === 'BUY' ? 'bg-rose-500 text-white shadow-lg shadow-rose-500/20' : 'bg-slate-800 text-rose-300/80 hover:bg-slate-700'"
        @click="side = 'BUY'; fillDefaultPrice()"
      >
        买入
      </button>
      <button
        class="rounded-md py-2 text-sm font-bold transition"
        :class="side === 'SELL' ? 'bg-emerald-500 text-slate-950 shadow-lg shadow-emerald-500/20' : 'bg-slate-800 text-emerald-300/80 hover:bg-slate-700'"
        @click="side = 'SELL'; fillDefaultPrice()"
      >
        卖出
      </button>
    </div>

    <!-- 委托类型 -->
    <div class="mb-3 grid grid-cols-4 gap-1">
      <button
        v-for="opt in orderTypeOptions"
        :key="opt.key"
        class="rounded py-1.5 text-xs font-medium transition"
        :title="opt.desc"
        :class="orderType === opt.key ? 'bg-slate-700 text-white' : 'bg-slate-900 text-slate-400 hover:text-slate-200'"
        @click="orderType = opt.key"
      >
        {{ opt.label }}
      </button>
    </div>

    <!-- 价格 -->
    <div class="mb-3">
      <div class="mb-1 flex justify-between text-[11px] text-slate-400">
        <span>委托价格 ({{ currency }})</span>
        <span>区间：{{ priceRangeHint }}</span>
      </div>
      <div v-if="orderType !== 'MARKET'" class="flex items-center gap-1.5">
        <button class="h-9 w-9 rounded bg-slate-800 font-mono text-sm text-slate-200 hover:bg-slate-700" @click="stepPrice(-1)">-</button>
        <input
          v-model="priceStr"
          type="number"
          step="any"
          class="h-9 flex-1 rounded border border-slate-700 bg-slate-900 px-2 text-center font-mono text-sm text-white outline-none focus:border-sky-500"
        />
        <button class="h-9 w-9 rounded bg-slate-800 font-mono text-sm text-slate-200 hover:bg-slate-700" @click="stepPrice(1)">+</button>
      </div>
      <div v-else class="flex h-9 items-center justify-center rounded border border-slate-800 bg-slate-900/60 text-xs text-slate-400">
        市价委托（按对手盘口撮合）
      </div>
      <div v-if="orderType !== 'MARKET'" class="mt-1.5 flex gap-1.5 text-[11px]">
        <button class="rounded bg-slate-800/70 px-2 py-0.5 text-slate-300 hover:bg-slate-700" @click="fillDefaultPrice">
          {{ side === 'BUY' ? '卖一对手价' : '买一对手价' }}
        </button>
        <button
          v-if="quote?.last"
          class="rounded bg-slate-800/70 px-2 py-0.5 text-slate-300 hover:bg-slate-700"
          @click="priceStr = toNum(quote.last).toFixed(digits)"
        >
          最新价 {{ toNum(quote.last).toFixed(digits) }}
        </button>
      </div>
    </div>

    <!-- 数量 -->
    <div class="mb-3">
      <div class="mb-1 flex justify-between text-[11px] text-slate-400">
        <span>委托数量 (每手 {{ lotSize }})</span>
        <span>{{ side === 'BUY' ? '预估可买' : '当前可卖' }} <b class="font-mono text-slate-200">{{ maxQty }}</b></span>
      </div>
      <input
        v-model="qtyStr"
        type="number"
        min="0"
        class="h-9 w-full rounded border border-slate-700 bg-slate-900 px-3 font-mono text-sm text-white outline-none focus:border-sky-500"
      />
      <div class="mt-1.5 grid grid-cols-4 gap-1.5">
        <button class="rounded bg-slate-800/70 py-1 text-[11px] text-slate-300 hover:bg-slate-700" @click="setRatio(0.25)">25%</button>
        <button class="rounded bg-slate-800/70 py-1 text-[11px] text-slate-300 hover:bg-slate-700" @click="setRatio(0.5)">50%</button>
        <button class="rounded bg-slate-800/70 py-1 text-[11px] text-slate-300 hover:bg-slate-700" @click="setRatio(1)">全仓/全卖</button>
        <button class="rounded bg-slate-800/70 py-1 text-[11px] text-slate-300 hover:bg-slate-700" @click="qtyStr = String(side === 'BUY' ? lotSize : Math.min(lotSize, maxSellQty))">
          1 手
        </button>
      </div>
      <p v-if="qtyError && qtyStr !== ''" class="mt-1 text-[11px] text-amber-400">{{ qtyError }}</p>
    </div>

    <!-- 预估与资金信息 -->
    <div class="mb-3 space-y-1.5 rounded-md bg-slate-900/80 p-2.5 text-xs">
      <div class="flex justify-between">
        <span class="text-slate-400">预估成交额</span>
        <span class="font-mono text-slate-100">{{ fmtCcy(referencePrice * qtyNum) }}</span>
      </div>
      <div class="flex justify-between">
        <span class="text-slate-400">预估手续费</span>
        <span class="font-mono text-slate-300">≈ {{ fmtMoney(estimatedFee) }} {{ currency }}</span>
      </div>
      <div class="flex justify-between">
        <span class="text-slate-400">可用资金</span>
        <span class="font-mono text-slate-200">{{ fmtCcy(cashAvailable) }}</span>
      </div>
      <div class="flex justify-between">
        <span class="text-slate-400">持仓 (可卖)</span>
        <span class="font-mono text-slate-200">
          {{ position?.totalQty || 0 }} <span class="text-slate-500">/</span> {{ position?.availableQty || 0 }}
        </span>
      </div>
    </div>

    <!-- T+1 / 规则提示 -->
    <div class="mb-3 rounded border border-sky-500/20 bg-sky-500/5 px-2.5 py-1.5 text-[11px] leading-relaxed text-sky-200/80">
      <template v-if="instrument?.tPlus === 1">
        当前标的为 <b>T+1</b>：当日买入需日终清算后解锁卖出；卖出允许零股。
      </template>
      <template v-else>
        当前标的支持 <b>T+0</b> 回转交易：当日买入可立即卖出。
      </template>
    </div>

    <button
      class="w-full rounded-md py-2.5 text-sm font-bold transition disabled:cursor-not-allowed disabled:opacity-50"
      :class="side === 'BUY' ? 'bg-rose-500 text-white hover:bg-rose-600' : 'bg-emerald-500 text-slate-950 hover:bg-emerald-400'"
      :disabled="submitting || !!qtyError"
      @click="handleSubmit"
    >
      {{ submitting ? '提交中...' : side === 'BUY' ? '确认买入' : '确认卖出' }}
    </button>
  </div>
</template>
