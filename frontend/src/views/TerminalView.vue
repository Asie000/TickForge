<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import type { InstrumentDto, QuoteView } from '@/types'
import { MARKET_LABELS } from '@/types'
import { changeClass, fmtCompact, fmtMoney, fmtPct, fmtPrice, priceDigits, toNum } from '@/utils/format'
import KlinePanel from '@/components/KlinePanel.vue'
import OrderBookPanel from '@/components/OrderBookPanel.vue'
import TradeTicket from '@/components/TradeTicket.vue'
import AccountPanel from '@/components/AccountPanel.vue'

const market = useMarketStore()
const trading = useTradingStore()
const route = useRoute()
const router = useRouter()

const marketFilter = ref<string>('ALL')
const onlyWatchlist = ref(false)
const sortBy = ref<'watch' | 'pctDesc' | 'pctAsc'>('watch')
const prefill = ref<{ price: number; seq: number } | null>(null)
let prefillSeq = 0

// 路由 ?symbol=xxx 同步选中
watch(
  () => route.query.symbol,
  (sym) => {
    if (typeof sym === 'string' && sym.trim()) {
      const s = sym.toUpperCase()
      if (!market.instrumentBySymbol(s)) market.selectSymbol(s)
      else market.selectSymbol(s)
    }
  },
  { immediate: true },
)

watch(() => market.selectedSymbol, (sym) => {
  prefill.value = null
  if (route.query.symbol !== sym) {
    router.replace({ name: 'terminal', query: { symbol: sym } })
  }
})

const filteredInstruments = computed(() => {
  let list = market.instruments
  if (marketFilter.value !== 'ALL') {
    list = list.filter((i) => i.market === marketFilter.value)
  }
  if (onlyWatchlist.value) {
    list = list.filter((i) => i.inWatchlist)
  }
  const arr = [...list]
  arr.sort((a, b) => {
    if (sortBy.value === 'pctDesc') return pctOf(b.symbol) - pctOf(a.symbol)
    if (sortBy.value === 'pctAsc') return pctOf(a.symbol) - pctOf(b.symbol)
    if (a.inWatchlist !== b.inWatchlist) return a.inWatchlist ? -1 : 1
    return a.symbol.localeCompare(b.symbol)
  })
  return arr
})

function pctOf(symbol: string) {
  return toNum(market.quotes[symbol]?.changePct)
}

const digits = computed(() =>
  priceDigits(market.selectedInstrument?.tickSize, market.selectedInstrument?.market),
)

const changeAmount = computed(() => {
  const q = market.selectedQuote
  if (!q) return 0
  return toNum(q.last) - toNum(q.prevClose)
})

function selectSymbol(ins: InstrumentDto) {
  market.selectSymbol(ins.symbol)
}

function selectSymbolByStr(sym: string) {
  market.selectSymbol(sym)
}

function pickPrice(price: number) {
  prefill.value = { price, seq: ++prefillSeq }
}

function balanceOf(ccy: string) {
  return trading.account?.balances.find((b) => b.currency === ccy)
}

const marketTabs = [
  { key: 'ALL', label: '全部' },
  { key: 'CN_A', label: 'A股' },
  { key: 'CN_ETF', label: 'ETF' },
  { key: 'HK', label: '港股' },
  { key: 'US', label: '美股' },
]
</script>

<template>
  <div class="mx-auto max-w-[1920px] p-3">
    <div class="grid grid-cols-1 gap-3 xl:grid-cols-[235px_minmax(0,1fr)_330px]">
      <!-- 左栏：标的列表 -->
      <aside class="tf-card flex flex-col overflow-hidden lg:h-[calc(100vh-86px)] lg:min-h-[680px]">
        <div class="border-b border-tf-border p-2.5">
          <div class="grid grid-cols-5 gap-1">
            <button
              v-for="t in marketTabs"
              :key="t.key"
              class="rounded py-1 text-[11px] font-medium transition"
              :class="marketFilter === t.key ? 'bg-sky-500/20 text-sky-300' : 'text-slate-400 hover:bg-slate-800'"
              @click="marketFilter = t.key"
            >
              {{ t.label }}
            </button>
          </div>
          <div class="mt-2 flex items-center justify-between text-[11px]">
            <label class="flex cursor-pointer items-center gap-1 text-slate-400">
              <input v-model="onlyWatchlist" type="checkbox" class="accent-sky-500" />
              只看自选
            </label>
            <select v-model="sortBy" class="rounded bg-slate-900 px-1.5 py-0.5 text-slate-300 outline-none border border-slate-700">
              <option value="watch">自选优先</option>
              <option value="pctDesc">涨幅排序</option>
              <option value="pctAsc">跌幅排序</option>
            </select>
          </div>
        </div>

        <div class="flex-1 overflow-y-auto">
          <div
            v-for="ins in filteredInstruments"
            :key="ins.symbol"
            class="flex cursor-pointer items-center justify-between border-b border-slate-800/60 px-2.5 py-2.5 transition hover:bg-slate-800/40"
            :class="market.selectedSymbol === ins.symbol ? 'bg-sky-500/10 border-l-2 border-l-sky-400' : ''"
            @click="selectSymbol(ins)"
          >
            <div class="min-w-0">
              <div class="flex items-center gap-1.5">
                <span class="truncate text-xs font-medium text-slate-100">{{ ins.name }}</span>
              </div>
              <div class="mt-0.5 flex items-center gap-1.5 font-mono text-[10px] text-slate-500">
                <span>{{ ins.symbol }}</span>
                <span class="rounded bg-slate-800 px-1 text-[9px] text-slate-400">{{ MARKET_LABELS[ins.market] }}</span>
              </div>
            </div>
            <div class="text-right font-mono">
              <div class="text-xs font-semibold" :class="market.quotes[ins.symbol] ? changeClass(toNum(market.quotes[ins.symbol].changePct), market.upIsRed) : 'text-slate-400'">
                {{ market.quotes[ins.symbol] ? fmtPrice(market.quotes[ins.symbol].last, priceDigits(ins.tickSize, ins.market)) : '--' }}
              </div>
              <div class="mt-0.5 text-[10px]" :class="market.quotes[ins.symbol] ? changeClass(toNum(market.quotes[ins.symbol].changePct), market.upIsRed) : 'text-slate-500'">
                {{ market.quotes[ins.symbol] ? fmtPct(market.quotes[ins.symbol].changePct) : '--' }}
              </div>
            </div>
          </div>
        </div>
      </aside>

      <!-- 中栏：行情概要 + K线 + 持仓委托 -->
      <section class="flex min-w-0 flex-col gap-3">
        <div class="tf-card px-4 py-3">
          <div class="flex flex-wrap items-center gap-x-6 gap-y-3">
            <div>
              <div class="flex items-center gap-2">
                <h1 class="text-lg font-bold text-white">{{ market.selectedInstrument?.name || market.selectedSymbol }}</h1>
                <span class="rounded bg-slate-800 px-1.5 py-0.5 text-[10px] text-slate-300">
                  {{ MARKET_LABELS[market.selectedInstrument?.market || ''] || market.selectedInstrument?.market }}
                </span>
                <span
                  class="rounded px-1.5 py-0.5 text-[10px]"
                  :class="market.selectedQuote?.marketStatus === 'OPEN' ? 'bg-emerald-500/15 text-emerald-300' : 'bg-slate-800 text-slate-400'"
                >
                  {{ market.selectedQuote?.marketStatus === 'OPEN' ? '交易中' : (market.selectedQuote?.marketStatus || '模拟运行中') }}
                </span>
              </div>
              <div class="mt-0.5 font-mono text-xs text-slate-400">{{ market.selectedSymbol }} · {{ market.selectedInstrument?.currency }} · 流动性 {{ market.selectedInstrument?.liquidityMode }}</div>
            </div>

            <div class="flex items-baseline gap-2.5">
              <span class="font-mono text-3xl font-bold" :class="changeClass(toNum(market.selectedQuote?.changePct), market.upIsRed)">
                {{ market.selectedQuote ? fmtPrice(market.selectedQuote.last, digits) : '--' }}
              </span>
              <span class="font-mono text-sm font-semibold" :class="changeClass(toNum(market.selectedQuote?.changePct), market.upIsRed)">
                {{ changeAmount > 0 ? '+' : '' }}{{ fmtPrice(changeAmount, digits) }}
                ({{ market.selectedQuote ? fmtPct(market.selectedQuote.changePct) : '--' }})
              </span>
            </div>

            <div class="ml-auto grid grid-cols-3 gap-x-6 gap-y-1.5 text-xs sm:grid-cols-6">
              <div>
                <div class="text-[10px] text-slate-500">今开</div>
                <div class="font-mono text-slate-200">{{ market.selectedQuote ? fmtPrice(market.selectedQuote.open, digits) : '--' }}</div>
              </div>
              <div>
                <div class="text-[10px] text-slate-500">最高</div>
                <div class="font-mono text-rose-400">{{ market.selectedQuote ? fmtPrice(market.selectedQuote.high, digits) : '--' }}</div>
              </div>
              <div>
                <div class="text-[10px] text-slate-500">最低</div>
                <div class="font-mono text-emerald-400">{{ market.selectedQuote ? fmtPrice(market.selectedQuote.low, digits) : '--' }}</div>
              </div>
              <div>
                <div class="text-[10px] text-slate-500">昨收</div>
                <div class="font-mono text-slate-300">{{ market.selectedQuote ? fmtPrice(market.selectedQuote.prevClose, digits) : '--' }}</div>
              </div>
              <div>
                <div class="text-[10px] text-slate-500">成交量</div>
                <div class="font-mono text-slate-200">{{ fmtCompact(market.selectedQuote?.volume) }}</div>
              </div>
              <div>
                <div class="text-[10px] text-slate-500">行情来源</div>
                <div class="font-mono text-sky-300">{{ market.selectedQuote?.source || '--' }}</div>
              </div>
            </div>
          </div>
        </div>

        <KlinePanel :symbol="market.selectedSymbol" :quote="market.selectedQuote" />

        <AccountPanel @select-symbol="selectSymbolByStr" />
      </section>

      <!-- 右栏：五档盘口 + 下单 + 资金 -->
      <aside class="flex flex-col gap-3">
        <OrderBookPanel
          :symbol="market.selectedSymbol"
          :quote="market.selectedQuote"
          :instrument="market.selectedInstrument"
          @pick-price="pickPrice"
        />
        <TradeTicket
          :symbol="market.selectedSymbol"
          :quote="market.selectedQuote"
          :instrument="market.selectedInstrument"
          :prefill="prefill"
        />

        <!-- 多币种资金汇总 -->
        <div class="tf-card p-3">
          <div class="mb-2 flex items-center justify-between">
            <span class="text-sm font-semibold text-slate-200">多币种资金</span>
            <span class="text-[11px] text-slate-400">默认账户</span>
          </div>
          <div class="space-y-2 text-xs">
            <div v-for="ccy in ['CNY', 'HKD', 'USD']" :key="ccy" class="flex items-center justify-between rounded bg-slate-900/70 px-2.5 py-2">
              <div>
                <div class="font-semibold text-slate-200">{{ ccy }}</div>
                <div class="text-[10px] text-slate-500">冻结 {{ fmtMoney(balanceOf(ccy)?.frozen, 0) }}</div>
              </div>
              <div class="text-right font-mono text-slate-100">
                {{ fmtMoney(balanceOf(ccy)?.available) }}
                <div class="text-[10px] text-slate-500">可用余额</div>
              </div>
            </div>
          </div>
        </div>
      </aside>
    </div>
  </div>
</template>
