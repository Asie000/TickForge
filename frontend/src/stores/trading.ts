import { defineStore } from 'pinia'
import { computed, reactive, ref } from 'vue'
import { cancelAllOrders, cancelOrder, getAccount, getOrders, getTrades, submitOrder } from '@/api/market'
import { marketSocket } from './market'
import type {
  AccountSummary,
  OrderSubmitResponse,
  OrderTypeCode,
  OrderView,
  SideCode,
  TradeRow,
} from '@/types'

export interface ToastItem {
  id: number
  kind: 'success' | 'error' | 'info'
  title: string
  detail?: string
}

let toastSeq = 1

export const useTradingStore = defineStore('trading', () => {
  const account = ref<AccountSummary | null>(null)
  const orders = ref<OrderView[]>([])
  const trades = ref<TradeRow[]>([])
  const toastItems = reactive<ToastItem[]>([])
  const tradeListeners: Array<(symbol: string) => void> = []
  let booted = false
  let refreshTimer: number | null = null
  let tradeRefreshTimer: number | null = null

  const positionsBySymbol = computed(() => {
    const map: Record<string, NonNullable<AccountSummary['positions']>[number]> = {}
    for (const p of account.value?.positions || []) {
      map[p.symbol] = p
    }
    return map
  })

  function positionFor(symbol: string) {
    return positionsBySymbol.value[symbol]
  }

  function pushToast(kind: ToastItem['kind'], title: string, detail?: string) {
    const item: ToastItem = { id: toastSeq++, kind, title, detail }
    toastItems.push(item)
    if (toastItems.length > 5) toastItems.shift()
    window.setTimeout(() => removeToast(item.id), 5200)
  }

  function removeToast(id: number) {
    const idx = toastItems.findIndex((t) => t.id === id)
    if (idx >= 0) toastItems.splice(idx, 1)
  }

  async function refreshAccount() {
    try {
      account.value = await getAccount()
    } catch {
      // ignore transient
    }
  }

  async function refreshOrders() {
    try {
      orders.value = await getOrders(undefined, 200)
    } catch {
      // ignore
    }
  }

  async function refreshTrades() {
    try {
      trades.value = await getTrades(undefined, 200)
    } catch {
      // ignore
    }
  }

  function scheduleFastRefresh() {
    if (refreshTimer !== null) return
    refreshTimer = window.setTimeout(() => {
      refreshTimer = null
      refreshAccount()
      refreshOrders()
    }, 250)
  }

  function scheduleTradeRefresh() {
    if (tradeRefreshTimer !== null) return
    tradeRefreshTimer = window.setTimeout(() => {
      tradeRefreshTimer = null
      refreshTrades()
      refreshAccount()
    }, 350)
  }

  function boot() {
    if (booted) return
    booted = true

    marketSocket.on('ORDER_UPDATE', (o: OrderView) => {
      const idx = orders.value.findIndex((x) => x.orderId === o.orderId)
      if (idx >= 0) {
        orders.value[idx] = o
      } else {
        orders.value.unshift(o)
      }
      orders.value = [...orders.value].sort((a, b) => b.orderId - a.orderId).slice(0, 300)
      scheduleFastRefresh()
    })

    marketSocket.on('TRADE', (data: any) => {
      scheduleTradeRefresh()
      if (data?.symbol) tradeListeners.forEach((fn) => fn(data.symbol))
    })

    refreshAccount()
    refreshOrders()
    refreshTrades()
    window.setInterval(() => {
      refreshAccount()
      refreshOrders()
    }, 15_000)
  }

  async function placeOrder(payload: {
    symbol: string
    side: SideCode
    orderType: OrderTypeCode
    price?: number | null
    qty: number
  }): Promise<OrderSubmitResponse> {
    try {
      const resp = await submitOrder(payload)
      await Promise.all([refreshAccount(), refreshOrders(), refreshTrades()])
      if (resp.success) {
        const sideTxt = payload.side === 'BUY' ? '买入' : '卖出'
        if (resp.status === 'CANCELED') {
          if (resp.filledQty > 0) {
            pushToast('info', `${sideTxt}部分成交后余量撤销`, `${payload.symbol} 成交 ${resp.filledQty}/${resp.qty}，撤销 ${resp.canceledQty}（IOC/FOK）`)
          } else {
            pushToast('info', `${sideTxt}未成交已撤单`, `${payload.symbol} 对手盘不足或无法成交，未成交尾量已撤销`)
          }
        } else {
          pushToast(
            resp.status === 'FILLED' ? 'success' : 'info',
            `${sideTxt}委托${statusLabel(resp.status)}`,
            `${payload.symbol} 成交 ${resp.filledQty}/${resp.qty}，均价 ${Number(resp.avgFillPrice || 0).toFixed(3)}`,
          )
        }
      } else {
        pushToast('error', '委托被拒', `${payload.symbol}：${resp.rejectReason || '未知原因'}`)
      }
      return resp
    } catch (e: any) {
      pushToast('error', '下单请求失败', e?.message || '网络异常')
      throw e
    }
  }

  async function cancel(orderId: number, symbol: string) {
    const res = await cancelOrder(orderId, symbol)
    await Promise.all([refreshAccount(), refreshOrders()])
    if (res.success) {
      pushToast('info', '撤单成功', `${symbol} #${orderId}`)
    } else {
      pushToast('error', '撤单失败', `${symbol} #${orderId}：${res.rejectReason || '不可撤'}`)
    }
    return res
  }

  async function cancelAll(symbol?: string) {
    const res = await cancelAllOrders(symbol)
    await Promise.all([refreshAccount(), refreshOrders()])
    if (res.canceled > 0) {
      pushToast('info', '一键撤单完成', `已撤 ${res.canceled} 笔${res.failed > 0 ? `，失败 ${res.failed} 笔` : ''}`)
    } else if (res.total === 0) {
      pushToast('info', '当前无活跃挂单', symbol ? `${symbol} 暂无可撤委托` : '全部标的暂无可撤委托')
    } else {
      pushToast('error', '撤单未成功', `共尝试 ${res.total} 笔，均未能撤销`)
    }
    return res
  }

  function onUserTrade(fn: (symbol: string) => void): () => void {
    tradeListeners.push(fn)
    return () => {
      const idx = tradeListeners.indexOf(fn)
      if (idx >= 0) tradeListeners.splice(idx, 1)
    }
  }

  function statusLabel(s: string) {
    return {
      FILLED: '已全部成交',
      PARTIALLY_FILLED: '部分成交（余量挂单中）',
      CANCELED: '已撤单',
      NEW: '已挂单',
    }[s] || s
  }

  return {
    account,
    orders,
    trades,
    toastItems,
    positionFor,
    pushToast,
    removeToast,
    refreshAccount,
    refreshOrders,
    refreshTrades,
    boot,
    placeOrder,
    cancel,
    cancelAll,
    onUserTrade,
  }
})
