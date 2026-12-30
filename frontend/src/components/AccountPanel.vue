<script setup lang="ts">
import { computed, ref } from 'vue'
import type { OrderView } from '@/types'
import { STATUS_LABELS, rejectText } from '@/types'
import { changeClass, fmtMoney, formatClock, toNum } from '@/utils/format'
import { useMarketStore } from '@/stores/market'
import { useTradingStore } from '@/stores/trading'
import { settleMarket } from '@/api/market'

const emit = defineEmits<{ (e: 'select-symbol', symbol: string): void }>()

const market = useMarketStore()
const trading = useTradingStore()
type TabKey = 'positions' | 'openOrders' | 'orders' | 'trades'
const activeTab = ref<TabKey>('positions')
const settling = ref(false)

const openOrders = computed(() =>
  trading.orders.filter((o) => o.status === 'NEW' || o.status === 'PARTIALLY_FILLED' || o.status === 'PENDING_NEW'),
)

function canCancel(o: OrderView) {
  return o.status === 'NEW' || o.status === 'PARTIALLY_FILLED' || o.status === 'PENDING_NEW'
}

async function handleSettle() {
  settling.value = true
  try {
    await settleMarket('CN_A')
    await trading.refreshAccount()
    trading.pushToast('success', 'A 股 T+1 日终清算完成', '当日买入持仓已解锁为可卖数量')
  } catch (e: any) {
    trading.pushToast('error', '清算被拒绝', e?.message || '手动日结未开启')
  } finally {
    settling.value = false
  }
}

function exportTradesCsv() {
  if (!trading.trades.length) return
  const headers = ['trade_id', 'executed_at', 'symbol', 'price', 'qty', 'fee_buyer', 'fee_seller']
  const esc = (v: any) => {
    const s = String(v ?? '')
    return /[",\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
  }
  const lines = [headers.join(',')]
  for (const t of trading.trades as any[]) {
    lines.push(headers.map((h) => esc(t[h])).join(','))
  }
  const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `tickforge-trades-${new Date().toISOString().slice(0, 10)}.csv`
  document.body.appendChild(a)
  a.click()
  a.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function tradeSideLabel(row: any) {
  const buyBot = row.buy_order_id < 0
  const sellBot = row.sell_order_id < 0
  if (!buyBot && sellBot) return { text: '买入(对做市)', cls: 'text-rose-400' }
  if (buyBot && !sellBot) return { text: '卖出(对做市)', cls: 'text-emerald-400' }
  return { text: '互撮', cls: 'text-sky-400' }
}
</script>

<template>
  <div class="tf-card flex flex-col overflow-hidden">
    <div class="flex flex-wrap items-center justify-between border-b border-tf-border px-3 py-2">
      <div class="flex items-center gap-1 text-xs">
        <button
          class="rounded-md px-3 py-1.5 font-medium"
          :class="activeTab === 'positions' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          @click="activeTab = 'positions'"
        >
          持仓 ({{ trading.account?.positions?.length || 0 }})
        </button>
        <button
          class="rounded-md px-3 py-1.5 font-medium"
          :class="activeTab === 'openOrders' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          @click="activeTab = 'openOrders'"
        >
          当前挂单 ({{ openOrders.length }})
        </button>
        <button
          class="rounded-md px-3 py-1.5 font-medium"
          :class="activeTab === 'orders' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          @click="activeTab = 'orders'"
        >
          全部委托
        </button>
        <button
          class="rounded-md px-3 py-1.5 font-medium"
          :class="activeTab === 'trades' ? 'bg-slate-700 text-white' : 'text-slate-400 hover:text-slate-200'"
          @click="activeTab = 'trades'"
        >
          成交记录
        </button>
      </div>

      <div class="flex items-center gap-2 text-xs">
        <span v-if="trading.account" class="hidden text-slate-400 sm:inline">
          可用折 CNY ¥{{ fmtMoney(trading.account.totalAvailableCny) }}
        </span>
        <button
          v-if="market.allowManualSettle"
          class="rounded border border-slate-700 px-2 py-1 text-[11px] text-slate-400 hover:border-sky-500/50 hover:text-sky-300"
          title="手动执行 A 股日终清算（仅测试模式开放）"
          :disabled="settling"
          @click="handleSettle"
        >
          {{ settling ? '清算中...' : 'T+1 日结测试' }}
        </button>
        <button
          v-if="openOrders.length > 0"
          class="rounded border border-rose-500/40 px-2 py-1 text-[11px] text-rose-300 hover:bg-rose-500/20"
          @click="trading.cancelAll()"
        >
          一键全撤 ({{ openOrders.length }})
        </button>
        <button
          v-if="activeTab === 'trades' && trading.trades.length > 0"
          class="rounded border border-slate-700 px-2 py-1 text-[11px] text-slate-300 hover:border-sky-500/50 hover:text-sky-300"
          @click="exportTradesCsv"
        >
          导出 CSV
        </button>
        <button
          class="rounded border border-slate-700 px-2 py-1 text-[11px] text-slate-400 hover:text-slate-200"
          @click="trading.refreshAccount(); trading.refreshOrders(); trading.refreshTrades()"
        >
          刷新
        </button>
      </div>
    </div>

    <div class="max-h-64 min-h-44 overflow-auto">
      <!-- 持仓 -->
      <table v-if="activeTab === 'positions'" class="w-full text-left text-xs">
        <thead class="sticky top-0 bg-[#101724] text-[11px] text-slate-400">
          <tr>
            <th class="px-3 py-2 font-medium">标的</th>
            <th class="px-3 py-2 font-medium text-right">持仓 / 可卖</th>
            <th class="px-3 py-2 font-medium text-right">成本价</th>
            <th class="px-3 py-2 font-medium text-right">现价</th>
            <th class="px-3 py-2 font-medium text-right">浮动盈亏</th>
            <th class="px-3 py-2 font-medium text-right">市值</th>
            <th class="px-3 py-2 font-medium">币种</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="p in trading.account?.positions || []"
            :key="p.symbol"
            class="cursor-pointer border-t border-slate-800/70 hover:bg-slate-800/40"
            @click="market.selectSymbol(p.symbol); emit('select-symbol', p.symbol)"
          >
            <td class="px-3 py-2.5">
              <div class="font-medium text-slate-200">{{ p.name }}</div>
              <div class="font-mono text-[10px] text-slate-500">{{ p.symbol }}</div>
            </td>
            <td class="px-3 py-2.5 text-right font-mono">
              {{ p.totalQty }} <span class="text-slate-500">/</span> <span class="text-sky-300">{{ p.availableQty }}</span>
            </td>
            <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ fmtMoney(p.avgCost, 3) }}</td>
            <td class="px-3 py-2.5 text-right font-mono text-slate-200">{{ fmtMoney(p.lastPrice, 3) }}</td>
            <td class="px-3 py-2.5 text-right font-mono font-semibold" :class="changeClass(toNum(p.unrealizedPnl), market.upIsRed)">
              {{ toNum(p.unrealizedPnl) > 0 ? '+' : '' }}{{ fmtMoney(p.unrealizedPnl) }}
            </td>
            <td class="px-3 py-2.5 text-right font-mono text-slate-300">{{ fmtMoney(p.marketValue) }}</td>
            <td class="px-3 py-2.5 text-slate-400">{{ p.currency }}</td>
          </tr>
          <tr v-if="!trading.account?.positions?.length">
            <td colspan="7" class="py-10 text-center text-slate-500">暂无持仓，去右侧下第一笔单子吧</td>
          </tr>
        </tbody>
      </table>

      <!-- 挂单 / 全部委托 -->
      <table v-else-if="activeTab === 'openOrders' || activeTab === 'orders'" class="w-full text-left text-xs">
        <thead class="sticky top-0 bg-[#101724] text-[11px] text-slate-400">
          <tr>
            <th class="px-3 py-2 font-medium">单号</th>
            <th class="px-3 py-2 font-medium">标的</th>
            <th class="px-3 py-2 font-medium">方向</th>
            <th class="px-3 py-2 font-medium">类型</th>
            <th class="px-3 py-2 font-medium text-right">委托价</th>
            <th class="px-3 py-2 font-medium text-right">数量/成交</th>
            <th class="px-3 py-2 font-medium">状态</th>
            <th class="px-3 py-2 font-medium text-right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="o in (activeTab === 'openOrders' ? openOrders : trading.orders)"
            :key="o.orderId"
            class="border-t border-slate-800/70 hover:bg-slate-800/30"
          >
            <td class="px-3 py-2 font-mono text-slate-400">#{{ o.orderId }}</td>
            <td class="px-3 py-2 font-mono text-slate-200">{{ o.symbol }}</td>
            <td class="px-3 py-2 font-semibold" :class="o.side === 'BUY' ? 'text-rose-400' : 'text-emerald-400'">
              {{ o.side === 'BUY' ? '买' : '卖' }}
            </td>
            <td class="px-3 py-2 text-slate-400">{{ o.orderType }}</td>
            <td class="px-3 py-2 text-right font-mono text-slate-200">
              {{ o.orderType === 'MARKET' ? '市价' : toNum(o.price).toFixed(3) }}
            </td>
            <td class="px-3 py-2 text-right font-mono text-slate-300">{{ o.qty }} / {{ o.filledQty }}</td>
            <td class="px-3 py-2" :title="rejectText(o.rejectReason)">
              <span :class="o.status === 'REJECTED' ? 'text-rose-400' : 'text-slate-200'">
                {{ STATUS_LABELS[o.status] || o.status }}
              </span>
            </td>
            <td class="px-3 py-2 text-right">
              <button
                v-if="canCancel(o)"
                class="rounded bg-slate-700 px-2 py-1 text-[11px] text-slate-100 hover:bg-rose-500"
                @click="trading.cancel(o.orderId, o.symbol)"
              >
                撤单
              </button>
            </td>
          </tr>
          <tr v-if="(activeTab === 'openOrders' ? openOrders : trading.orders).length === 0">
            <td colspan="8" class="py-10 text-center text-slate-500">暂无记录</td>
          </tr>
        </tbody>
      </table>

      <!-- 成交 -->
      <table v-else class="w-full text-left text-xs">
        <thead class="sticky top-0 bg-[#101724] text-[11px] text-slate-400">
          <tr>
            <th class="px-3 py-2 font-medium">时间</th>
            <th class="px-3 py-2 font-medium">标的</th>
            <th class="px-3 py-2 font-medium">方向</th>
            <th class="px-3 py-2 font-medium text-right">成交价</th>
            <th class="px-3 py-2 font-medium text-right">数量</th>
            <th class="px-3 py-2 font-medium text-right">买/卖方费用</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="t in trading.trades" :key="t.trade_id" class="border-t border-slate-800/70 hover:bg-slate-800/30">
            <td class="px-3 py-2 font-mono text-slate-400">{{ (t.executed_at || '').slice(11) }}</td>
            <td class="px-3 py-2 font-mono text-slate-200">{{ t.symbol }}</td>
            <td class="px-3 py-2 font-medium" :class="tradeSideLabel(t).cls">{{ tradeSideLabel(t).text }}</td>
            <td class="px-3 py-2 text-right font-mono text-slate-100">{{ toNum(t.price).toFixed(3) }}</td>
            <td class="px-3 py-2 text-right font-mono text-slate-300">{{ t.qty }}</td>
            <td class="px-3 py-2 text-right font-mono text-slate-400">{{ toNum(t.fee_buyer).toFixed(2) }} / {{ toNum(t.fee_seller).toFixed(2) }}</td>
          </tr>
          <tr v-if="!trading.trades.length">
            <td colspan="6" class="py-10 text-center text-slate-500">暂无成交记录</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>
