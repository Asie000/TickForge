<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { addInstrument, updateWatchlist } from '@/api/market'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import { MARKET_LABELS } from '@/types'
import { changeClass, fmtCompact, fmtPct, fmtPrice, priceDigits, toNum } from '@/utils/format'

const market = useMarketStore()
const trading = useTradingStore()
const router = useRouter()

const alertEnabled = ref(true)
const alertThreshold = ref(5)
const lastAlertMs: Record<string, number> = {}

// 自选标的涨跌幅绝对值超过阈值时弹出提醒（同一标的 5 分钟冷却，避免刷屏）
watch(
  () => market.instruments.map((i) => market.quotes[i.symbol]?.changePct),
  () => {
    if (!alertEnabled.value) return
    const now = Date.now()
    const threshold = Number(alertThreshold.value) || 5
    for (const ins of market.instruments) {
      if (!ins.inWatchlist) continue
      const q = market.quotes[ins.symbol]
      if (!q || q.stale) continue
      const pct = toNum(q.changePct)
      if (Math.abs(pct) >= threshold) {
        const last = lastAlertMs[ins.symbol] || 0
        if (now - last > 5 * 60_000) {
          lastAlertMs[ins.symbol] = now
          trading.pushToast(
            'info',
            '自选异动提醒',
            `${q.name} (${ins.symbol}) 当前涨跌幅 ${pct > 0 ? '+' : ''}${pct.toFixed(2)}%`,
          )
        }
      }
    }
  },
)

const activeMarket = ref<string>('ALL')
const keyword = ref('')
const minChangePct = ref<string>('')
const onlyWatch = ref(false)
const sortKey = ref<'changePct' | 'price' | 'volume'>('changePct')
const sortDir = ref<'desc' | 'asc'>('desc')
const manualSymbol = ref('')
const busySymbol = ref('')

const rows = computed(() => {
  return market.instruments
    .filter((i) => activeMarket.value === 'ALL' || i.market === activeMarket.value)
    .filter((i) => !onlyWatch.value || i.inWatchlist)
    .filter((i) => !keyword.value.trim() || i.symbol.includes(keyword.value.trim().toUpperCase()) || i.name.includes(keyword.value.trim()))
    .filter((i) => {
      if (minChangePct.value === '' || minChangePct.value === undefined) return true
      return toNum(market.quotes[i.symbol]?.changePct) >= Number(minChangePct.value)
    })
    .slice()
    .sort((a, b) => {
      const qa = market.quotes[a.symbol]
      const qb = market.quotes[b.symbol]
      let va = 0
      let vb = 0
      if (sortKey.value === 'changePct') {
        va = toNum(qa?.changePct)
        vb = toNum(qb?.changePct)
      } else if (sortKey.value === 'price') {
        va = toNum(qa?.last)
        vb = toNum(qb?.last)
      } else {
        va = qa?.volume || 0
        vb = qb?.volume || 0
      }
      return sortDir.value === 'desc' ? vb - va : va - vb
    })
})

function toggleSort(k: 'changePct' | 'price' | 'volume') {
  if (sortKey.value === k) sortDir.value = sortDir.value === 'desc' ? 'asc' : 'desc'
  else {
    sortKey.value = k
    sortDir.value = 'desc'
  }
}

async function toggleWatch(symbol: string, current: boolean) {
  busySymbol.value = symbol
  try {
    await updateWatchlist(symbol, !current)
    await market.reloadInstruments()
  } finally {
    busySymbol.value = ''
  }
}

async function addManual() {
  const raw = manualSymbol.value.trim().toUpperCase()
  if (!raw) return
  busySymbol.value = raw
  try {
    const ins = await addInstrument(raw)
    await market.reloadInstruments()
    market.selectSymbol(ins.symbol)
    manualSymbol.value = ''
  } catch (e: any) {
    alert(e?.message || '添加失败')
  } finally {
    busySymbol.value = ''
  }
}

function goTrade(symbol: string) {
  market.selectSymbol(symbol)
  router.push({ name: 'terminal', query: { symbol } })
}

onMounted(() => {
  if (!market.initialized) market.boot().catch(() => {})
})
</script>

<template>
  <div class="mx-auto max-w-[1600px] p-4">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-lg font-bold text-white">多市场自选与行情看板</h1>
        <p class="mt-0.5 text-xs text-slate-400">覆盖 A股 / ETF / 港股 / 美股，实时刷新、涨跌幅筛选与自选股管理</p>
      </div>
      <form class="flex items-center gap-2" @submit.prevent="addManual">
        <input
          v-model="manualSymbol"
          placeholder="新增标的 600036.SH / 09988.HK"
          class="w-64 rounded-md border border-slate-700 bg-slate-900 px-3 py-1.5 text-xs text-slate-100 outline-none focus:border-sky-500"
        />
        <button type="submit" class="rounded-md bg-sky-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-sky-500">
          添加标的
        </button>
      </form>
    </div>

    <div class="tf-card overflow-hidden">
      <!-- 筛选栏 -->
      <div class="flex flex-wrap items-center gap-4 border-b border-tf-border p-3 text-xs">
        <div class="flex items-center gap-1.5">
          <button
            v-for="t in [
              { k: 'ALL', l: '全部' },
              { k: 'CN_A', l: 'A股' },
              { k: 'CN_ETF', l: 'ETF' },
              { k: 'HK', l: '港股' },
              { k: 'US', l: '美股' },
            ]"
            :key="t.k"
            class="rounded-md px-3 py-1.5 font-medium transition"
            :class="activeMarket === t.k ? 'bg-sky-500/20 text-sky-300' : 'text-slate-400 hover:bg-slate-800'"
            @click="activeMarket = t.k"
          >
            {{ t.l }}
          </button>
        </div>
        <input
          v-model="keyword"
          placeholder="搜索代码 / 名称"
          class="rounded border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-slate-100 outline-none focus:border-sky-500"
        />
        <label class="flex items-center gap-1.5 text-slate-300">
          涨跌幅 ≥
          <input v-model="minChangePct" type="number" step="0.5" placeholder="如 1" class="w-16 rounded border border-slate-700 bg-slate-900 px-2 py-1 text-center outline-none" />
          %
        </label>
        <label class="flex cursor-pointer items-center gap-1.5 text-slate-300">
          <input v-model="onlyWatch" type="checkbox" class="accent-sky-500" />
          仅自选
        </label>
        <label class="flex items-center gap-1.5 text-slate-300" title="自选标的绝对涨跌幅超过阈值时弹窗提醒（5 分钟冷却）">
          <input v-model="alertEnabled" type="checkbox" class="accent-amber-500" />
          异动提醒 ±
          <input v-model.number="alertThreshold" type="number" min="0.5" step="0.5" class="w-14 rounded border border-slate-700 bg-slate-900 px-1.5 py-1 text-center outline-none" />
          %
        </label>
        <span class="ml-auto text-slate-500">共 {{ rows.length }} 个标的</span>
      </div>

      <div class="overflow-x-auto">
        <table class="w-full text-left text-xs">
          <thead class="bg-[#0e1520] text-[11px] text-slate-400">
            <tr>
              <th class="px-4 py-2.5 font-medium">标的</th>
              <th class="px-3 py-2.5 font-medium">市场</th>
              <th class="cursor-pointer px-3 py-2.5 text-right font-medium hover:text-sky-300" @click="toggleSort('price')">
                最新价 {{ sortKey === 'price' ? (sortDir === 'desc' ? '↓' : '↑') : '' }}
              </th>
              <th class="cursor-pointer px-3 py-2.5 text-right font-medium hover:text-sky-300" @click="toggleSort('changePct')">
                涨跌幅 {{ sortKey === 'changePct' ? (sortDir === 'desc' ? '↓' : '↑') : '' }}
              </th>
              <th class="px-3 py-2.5 text-right font-medium">今开</th>
              <th class="px-3 py-2.5 text-right font-medium">最高</th>
              <th class="px-3 py-2.5 text-right font-medium">最低</th>
              <th class="px-3 py-2.5 text-right font-medium">买一 / 卖一</th>
              <th class="cursor-pointer px-3 py-2.5 text-right font-medium hover:text-sky-300" @click="toggleSort('volume')">
                成交量 {{ sortKey === 'volume' ? (sortDir === 'desc' ? '↓' : '↑') : '' }}
              </th>
              <th class="px-3 py-2.5 text-center font-medium">自选</th>
              <th class="px-4 py-2.5 text-right font-medium">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="ins in rows" :key="ins.symbol" class="border-t border-slate-800/70 hover:bg-slate-800/30">
              <td class="px-4 py-2.5">
                <div class="font-medium text-slate-100">{{ ins.name }}</div>
                <div class="font-mono text-[10px] text-slate-500">{{ ins.symbol }}</div>
              </td>
              <td class="px-3 py-2.5">
                <span class="rounded bg-slate-800 px-1.5 py-0.5 text-[10px] text-slate-300">{{ MARKET_LABELS[ins.market] }}</span>
              </td>
              <td class="px-3 py-2.5 text-right font-mono font-semibold" :class="changeClass(toNum(market.quotes[ins.symbol]?.changePct), market.upIsRed)">
                {{ market.quotes[ins.symbol] ? fmtPrice(market.quotes[ins.symbol].last, priceDigits(ins.tickSize, ins.market)) : '--' }}
              </td>
              <td class="px-3 py-2.5 text-right font-mono font-semibold" :class="changeClass(toNum(market.quotes[ins.symbol]?.changePct), market.upIsRed)">
                {{ market.quotes[ins.symbol] ? fmtPct(market.quotes[ins.symbol].changePct) : '--' }}
              </td>
              <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ fmtPrice(market.quotes[ins.symbol]?.open, priceDigits(ins.tickSize, ins.market)) }}</td>
              <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ fmtPrice(market.quotes[ins.symbol]?.high, priceDigits(ins.tickSize, ins.market)) }}</td>
              <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ fmtPrice(market.quotes[ins.symbol]?.low, priceDigits(ins.tickSize, ins.market)) }}</td>
              <td class="px-3 py-2.5 text-right font-mono text-[11px] text-slate-400">
                <span class="text-rose-300">{{ market.quotes[ins.symbol]?.bids?.length ? fmtPrice(market.quotes[ins.symbol].bids[0].price, 2) : '--' }}</span>
                /
                <span class="text-emerald-300">{{ market.quotes[ins.symbol]?.asks?.length ? fmtPrice(market.quotes[ins.symbol].asks[0].price, 2) : '--' }}</span>
              </td>
              <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ fmtCompact(market.quotes[ins.symbol]?.volume) }}</td>
              <td class="px-3 py-2.5 text-center">
                <button
                  class="rounded px-2 py-1 text-xs transition"
                  :class="ins.inWatchlist ? 'bg-amber-400/15 text-amber-300' : 'bg-slate-800 text-slate-500 hover:text-slate-200'"
                  :disabled="busySymbol === ins.symbol"
                  @click="toggleWatch(ins.symbol, ins.inWatchlist)"
                >
                  ★
                </button>
              </td>
              <td class="px-4 py-2.5 text-right">
                <button class="rounded bg-sky-500/15 px-2.5 py-1 text-xs text-sky-300 hover:bg-sky-500/25" @click="goTrade(ins.symbol)">
                  去交易 →
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length">
              <td colspan="11" class="py-12 text-center text-slate-500">没有符合筛选条件的标的</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>
