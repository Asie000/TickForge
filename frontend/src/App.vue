<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import { addInstrument } from '@/api/market'
import { fmtMoney, toNum } from '@/utils/format'
import { MARKET_LABELS } from '@/types'

const market = useMarketStore()
const trading = useTradingStore()
const route = useRoute()
const router = useRouter()

const headerMarkets = ['CN_A', 'HK', 'US'] as const

const addInput = ref('')
const adding = ref(false)
const addError = ref('')
const modeSwitching = ref(false)

onMounted(async () => {
  trading.boot()
  try {
    await market.boot()
  } catch (e: any) {
    trading.pushToast('error', '初始化失败', e?.message || '后端未连接，请确认 8080 端口服务已启动')
  }
})

async function handleAddSymbol() {
  const raw = addInput.value.trim().toUpperCase()
  if (!raw) return
  adding.value = true
  addError.value = ''
  try {
    const ins = await addInstrument(raw)
    await market.reloadInstruments()
    market.selectSymbol(ins.symbol)
    trading.pushToast('success', '已添加标的', `${ins.name} (${ins.symbol})`)
    addInput.value = ''
    if (route.name !== 'terminal') router.push({ name: 'terminal' })
  } catch (e: any) {
    addError.value = e?.message || '添加失败'
  } finally {
    adding.value = false
  }
}

async function handleModeChange(mode: 'MOCK' | 'LIVE') {
  if (mode === market.feedMode || modeSwitching.value) return
  modeSwitching.value = true
  try {
    await market.changeFeedMode(mode)
    trading.pushToast(
      'info',
      mode === 'MOCK' ? '已切换模拟行情' : '已切换真实行情',
      mode === 'MOCK' ? '本地模拟随机行情驱动盘口' : '腾讯/东财/新浪多源实时拉取（非交易时段显示收盘快照）',
    )
  } catch (e: any) {
    trading.pushToast('error', '切换行情源失败', e?.message)
  } finally {
    modeSwitching.value = false
  }
}

function marketDot(status?: string, open?: boolean) {
  if (open) return 'bg-emerald-400'
  if (status === 'LUNCH_BREAK' || status === 'PRE_OPEN') return 'bg-amber-400'
  return 'bg-slate-500'
}

function marketStatusText(status?: string) {
  return (
    {
      OPEN: '交易中',
      WEEKEND_CLOSED: '周末休市',
      LUNCH_BREAK: '午休',
      PRE_OPEN: '盘前',
      CLOSED: '休市',
    }[status || ''] || status || '--'
  )
}
</script>

<template>
  <div class="flex min-h-full flex-col bg-tf-bg text-slate-100">
    <!-- 顶部全局栏 -->
    <header class="sticky top-0 z-30 border-b border-tf-border bg-[#0d131e]/95 backdrop-blur">
      <div class="flex flex-wrap items-center gap-3 px-4 py-2.5">
        <router-link to="/" class="flex items-center gap-2">
          <div class="flex h-8 w-8 items-center justify-center rounded-md bg-gradient-to-br from-rose-500 to-orange-500 font-black text-white shadow-lg shadow-rose-500/20">
            T
          </div>
          <div>
            <div class="text-base font-bold tracking-wide text-white">TickForge</div>
            <div class="text-[10px] uppercase tracking-widest text-slate-400">Quant Trading Terminal</div>
          </div>
        </router-link>

        <nav class="ml-4 flex items-center rounded-lg bg-slate-900/80 p-1 text-sm">
          <router-link
            to="/"
            class="rounded-md px-3 py-1.5 transition"
            :class="route.name === 'terminal' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          >
            看盘终端
          </router-link>
          <router-link
            to="/watchlist"
            class="rounded-md px-3 py-1.5 transition"
            :class="route.name === 'watchlist' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          >
            自选看板
          </router-link>
          <router-link
            to="/backtest"
            class="rounded-md px-3 py-1.5 transition"
            :class="route.name === 'backtest' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          >
            回测实验室
          </router-link>
          <router-link
            to="/journal"
            class="rounded-md px-3 py-1.5 transition"
            :class="route.name === 'journal' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          >
            错题本
          </router-link>
        </nav>

        <!-- 市场开闭市状态灯 -->
        <div class="ml-2 hidden items-center gap-3 text-xs lg:flex">
          <div v-for="m in headerMarkets" :key="m" class="flex items-center gap-1.5 rounded bg-slate-900/70 px-2 py-1">
            <span class="h-2 w-2 rounded-full" :class="marketDot(market.sessions[m]?.status, market.sessions[m]?.open)" />
            <span class="text-slate-300">{{ MARKET_LABELS[m] }}</span>
            <span class="text-[11px] text-slate-500">{{ marketStatusText(market.sessions[m]?.status) }}</span>
          </div>
        </div>

        <div class="ml-auto flex flex-wrap items-center gap-3">
          <!-- 添加标的 -->
          <form class="flex items-center gap-1.5" @submit.prevent="handleAddSymbol">
            <input
              v-model="addInput"
              placeholder="添加代码 600036.SH / 09988.HK"
              class="w-52 rounded-md border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-slate-200 outline-none focus:border-sky-500"
            />
            <button
              type="submit"
              :disabled="adding"
              class="rounded-md bg-slate-800 px-2.5 py-1.5 text-xs text-sky-300 hover:bg-slate-700 disabled:opacity-50"
            >
              {{ adding ? '...' : '+ 添加' }}
            </button>
          </form>

          <!-- MOCK / LIVE 切换 -->
          <div class="flex items-center rounded-lg border border-slate-700 bg-slate-900 p-0.5 text-xs">
            <button
              class="rounded-md px-2.5 py-1 font-medium transition"
              :class="market.feedMode === 'MOCK' ? 'bg-indigo-500 text-white' : 'text-slate-400 hover:text-slate-200'"
              @click="handleModeChange('MOCK')"
            >
              Mock 模拟
            </button>
            <button
              class="rounded-md px-2.5 py-1 font-medium transition"
              :class="market.feedMode === 'LIVE' ? 'bg-sky-600 text-white' : 'text-slate-400 hover:text-slate-200'"
              @click="handleModeChange('LIVE')"
            >
              Live 实盘
            </button>
          </div>

          <!-- WS 连接灯 -->
          <div class="flex items-center gap-1.5 text-xs" :title="market.wsConnected ? 'WebSocket 实时推送已连接' : 'WebSocket 断开，使用 REST 兜底轮询'">
            <span class="h-2 w-2 rounded-full" :class="market.wsConnected ? 'bg-emerald-400 shadow-[0_0_6px_#34d399]' : 'bg-amber-400'" />
            <span class="text-slate-400">{{ market.wsConnected ? 'WS 实时' : 'REST 轮询' }}</span>
          </div>

          <!-- 总资产 -->
          <div class="rounded-lg border border-slate-700/80 bg-slate-900 px-3 py-1 text-right">
            <div class="text-[10px] text-slate-400">总资产 (折 CNY)</div>
            <div class="font-mono text-sm font-semibold text-slate-100">
              ¥ {{ market.initialized && trading.account ? fmtMoney(trading.account.totalEquityCny) : '--' }}
            </div>
          </div>

          <button
            class="rounded-md border border-slate-700 bg-slate-900 px-2 py-1 text-[11px] text-slate-300 hover:bg-slate-800"
            @click="market.toggleUpColor"
            title="切换涨跌配色习惯"
          >
            {{ market.upIsRed ? '红涨绿跌' : '绿涨红跌' }}
          </button>
        </div>
      </div>
      <div v-if="addError" class="bg-rose-500/10 px-4 py-1 text-xs text-rose-300">添加失败：{{ addError }}</div>
    </header>

    <main class="flex-1">
      <router-view />
    </main>

    <!-- 全局 Toast -->
    <div class="pointer-events-none fixed right-4 top-16 z-50 flex w-80 flex-col gap-2">
      <div
        v-for="t in trading.toastItems"
        :key="t.id"
        class="pointer-events-auto cursor-pointer rounded-lg border px-3.5 py-2.5 shadow-xl backdrop-blur transition"
        :class="
          t.kind === 'success'
            ? 'border-emerald-500/40 bg-emerald-950/90 text-emerald-100'
            : t.kind === 'error'
              ? 'border-rose-500/40 bg-rose-950/90 text-rose-100'
              : 'border-sky-500/40 bg-slate-900/95 text-slate-100'
        "
        @click="trading.removeToast(t.id)"
      >
        <div class="text-sm font-semibold">{{ t.title }}</div>
        <div v-if="t.detail" class="mt-0.5 text-xs opacity-80">{{ t.detail }}</div>
      </div>
    </div>
  </div>
</template>
