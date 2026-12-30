import axios from 'axios'
import { getApiToken, promptForApiToken } from './auth'
import type {
  AccountSummary,
  BarItem,
  InstrumentDto,
  MarketStatusResponse,
  OrderSubmitResponse,
  OrderView,
  OrderTypeCode,
  QuoteView,
  SideCode,
  TradeRow,
} from '@/types'

export const http = axios.create({
  baseURL: import.meta.env.VITE_API_BASE || '',
  timeout: 15_000,
})

http.interceptors.request.use((config) => {
  const token = getApiToken()
  if (token) {
    if (!config.headers) config.headers = {} as any
    ;(config.headers as any)['X-TickForge-Token'] = token
  }
  return config
})

http.interceptors.response.use(
  (resp) => resp,
  async (err) => {
    const config = err?.config
    if (err?.response?.status === 401 && config && !config.__tokenRetried) {
      const token = await promptForApiToken()
      if (token) {
        config.__tokenRetried = true
        if (!config.headers) config.headers = {}
        config.headers['X-TickForge-Token'] = token
        return http.request(config)
      }
    }
    const msg = err?.response?.data?.message || err?.message || '网络请求失败'
    return Promise.reject(new Error(msg))
  },
)

export async function getInstruments(): Promise<InstrumentDto[]> {
  return (await http.get('/api/market/instruments')).data
}

export async function addInstrument(symbol: string, name?: string): Promise<InstrumentDto> {
  return (await http.post('/api/market/instruments', { symbol, name })).data
}

export async function updateWatchlist(symbol: string, inWatchlist: boolean): Promise<void> {
  await http.post('/api/market/watchlist', { symbol, inWatchlist })
}

export async function getQuotes(): Promise<QuoteView[]> {
  return (await http.get('/api/market/quotes')).data
}

export async function getQuote(symbol: string): Promise<QuoteView> {
  return (await http.get(`/api/market/quotes/${encodeURIComponent(symbol)}`)).data
}

export async function getBars(symbol: string, interval: string, limit = 300): Promise<BarItem[]> {
  return (await http.get(`/api/market/${encodeURIComponent(symbol)}/bars`, { params: { interval, limit } })).data
}

export async function getMarketStatus(): Promise<MarketStatusResponse> {
  return (await http.get('/api/market/status')).data
}

export async function setFeedMode(mode: 'MOCK' | 'LIVE'): Promise<MarketStatusResponse> {
  return (await http.post('/api/market/mode', { mode })).data
}

export async function submitOrder(payload: {
  symbol: string
  side: SideCode
  orderType: OrderTypeCode
  price?: number | null
  qty: number
}): Promise<OrderSubmitResponse> {
  return (await http.post('/api/orders', payload)).data
}

export async function cancelOrder(orderId: number, symbol: string): Promise<{ success: boolean; rejectReason?: string }> {
  return (await http.post(`/api/orders/${orderId}/cancel`, null, { params: { symbol } })).data
}

export async function cancelAllOrders(symbol?: string): Promise<{ total: number; canceled: number; failed: number; canceledIds: number[] }> {
  return (await http.post('/api/orders/cancel-all', null, { params: symbol ? { symbol } : undefined })).data
}

export async function getOrders(symbol?: string, limit = 200): Promise<OrderView[]> {
  return (await http.get('/api/orders', { params: { symbol, limit } })).data
}

export async function getTrades(symbol?: string, limit = 200): Promise<TradeRow[]> {
  return (await http.get('/api/trades', { params: { symbol, limit } })).data
}

export async function getAccount(): Promise<AccountSummary> {
  return (await http.get('/api/account')).data
}

export async function settleMarket(market: string): Promise<AccountSummary> {
  return (await http.post(`/api/account/settle/${market}`)).data
}
