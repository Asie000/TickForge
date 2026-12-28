<script setup lang="ts">
import { computed } from 'vue'
import type { InstrumentDto, QuoteView } from '@/types'
import { changeClass, fmtPrice, priceDigits, toNum } from '@/utils/format'
import { useMarketStore } from '@/stores/market'

const props = defineProps<{
  symbol: string
  quote: QuoteView | null
  instrument: InstrumentDto | undefined
}>()

const emit = defineEmits<{ (e: 'pick-price', price: number): void }>()
const market = useMarketStore()

const digits = computed(() => priceDigits(props.instrument?.tickSize, props.quote?.market))
const asksReversed = computed(() => {
  const list = (props.quote?.asks || []).slice(0, 5)
  const padded = [...list]
  while (padded.length < 5) padded.push({ price: 0, volume: 0, orderCount: 0 })
  return padded.reverse()
})
const bidsPadded = computed(() => {
  const list = (props.quote?.bids || []).slice(0, 5)
  const padded = [...list]
  while (padded.length < 5) padded.push({ price: 0, volume: 0, orderCount: 0 })
  return padded
})

const maxVol = computed(() => {
  let max = 1
  for (const l of [...(props.quote?.bids || []), ...(props.quote?.asks || [])]) {
    if (l.volume > max) max = l.volume
  }
  return max
})

const spread = computed(() => {
  const b = props.quote?.bids?.[0]?.price
  const a = props.quote?.asks?.[0]?.price
  if (b === undefined || a === undefined || toNum(a) <= 0) return '--'
  return (toNum(a) - toNum(b)).toFixed(digits.value)
})

const totalBidVol = computed(() => (props.quote?.bids || []).reduce((s, l) => s + l.volume, 0))
const totalAskVol = computed(() => (props.quote?.asks || []).reduce((s, l) => s + l.volume, 0))

const bidShare = computed(() => {
  const total = totalBidVol.value + totalAskVol.value
  return total > 0 ? Math.round((totalBidVol.value / total) * 100) : 50
})

function fmtVolCompact(v: number) {
  if (v >= 1e8) return (v / 1e8).toFixed(2) + '亿'
  if (v >= 1e4) return (v / 1e4).toFixed(2) + '万'
  return String(v)
}
</script>

<template>
  <div class="tf-card p-3">
    <div class="mb-2 flex items-center justify-between">
      <span class="text-sm font-semibold text-slate-200">五档盘口</span>
      <span class="text-[10px] text-slate-500">点击档位填价</span>
    </div>

    <!-- 卖盘 -->
    <div class="space-y-0.5 font-mono text-xs">
      <button
        v-for="(level, idx) in asksReversed"
        :key="'ask-' + idx"
        class="group relative flex w-full items-center justify-between overflow-hidden rounded px-2 py-1.5 text-left transition hover:bg-slate-700/50"
        :disabled="toNum(level.price) <= 0"
        @click="emit('pick-price', toNum(level.price))"
      >
        <div
          class="absolute inset-y-0 right-0 bg-emerald-500/10"
          :style="{ width: Math.min(100, (level.volume / maxVol) * 100) + '%' }"
        />
        <span class="relative w-10 text-slate-400">{{ 5 - idx === 1 ? '卖1' : '卖' + (5 - idx) }}</span>
        <span class="relative font-semibold" :class="toNum(level.price) > 0 ? 'text-emerald-400' : 'text-slate-600'">
          {{ toNum(level.price) > 0 ? fmtPrice(level.price, digits) : '--' }}
        </span>
        <span class="relative text-slate-300">{{ level.volume > 0 ? fmtVolCompact(level.volume) : '--' }}</span>
      </button>
    </div>

    <!-- 最新价与价差 -->
    <div class="my-2 flex items-center justify-between rounded-md bg-slate-900/80 px-2.5 py-2">
      <div class="font-mono text-lg font-bold" :class="changeClass(toNum(quote?.changePct), market.upIsRed)">
        {{ quote ? fmtPrice(quote.last, digits) : '--' }}
      </div>
      <div class="text-right text-[11px] text-slate-400">
        <div>价差 <span class="font-mono text-slate-200">{{ spread }}</span></div>
        <div v-if="quote" class="text-[10px] text-slate-500">{{ quote.source }}<span v-if="quote.stale" class="ml-1 text-amber-400">陈旧</span></div>
      </div>
    </div>

    <!-- 买盘 -->
    <div class="space-y-0.5 font-mono text-xs">
      <button
        v-for="(level, idx) in bidsPadded"
        :key="'bid-' + idx"
        class="relative flex w-full items-center justify-between overflow-hidden rounded px-2 py-1.5 text-left transition hover:bg-slate-700/50"
        :disabled="toNum(level.price) <= 0"
        @click="emit('pick-price', toNum(level.price))"
      >
        <div
          class="absolute inset-y-0 right-0 bg-rose-500/10"
          :style="{ width: Math.min(100, (level.volume / maxVol) * 100) + '%' }"
        />
        <span class="relative w-10 text-slate-400">{{ idx === 0 ? '买1' : '买' + (idx + 1) }}</span>
        <span class="relative font-semibold" :class="toNum(level.price) > 0 ? 'text-rose-400' : 'text-slate-600'">
          {{ toNum(level.price) > 0 ? fmtPrice(level.price, digits) : '--' }}
        </span>
        <span class="relative text-slate-300">{{ level.volume > 0 ? fmtVolCompact(level.volume) : '--' }}</span>
      </button>
    </div>

    <!-- 委比条 -->
    <div class="mt-3">
      <div class="mb-1 flex justify-between text-[10px] text-slate-400">
        <span class="text-rose-400">买盘 {{ bidShare }}%</span>
        <span class="text-emerald-400">{{ 100 - bidShare }}% 卖盘</span>
      </div>
      <div class="flex h-1.5 overflow-hidden rounded-full bg-emerald-500/60">
        <div class="h-full bg-rose-500" :style="{ width: bidShare + '%' }" />
      </div>
    </div>
  </div>
</template>
