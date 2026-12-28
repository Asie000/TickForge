export type MarketCode = 'CN_A' | 'CN_ETF' | 'HK' | 'US'
export type SideCode = 'BUY' | 'SELL'
export type OrderTypeCode = 'LIMIT' | 'MARKET' | 'IOC' | 'FOK'

export interface InstrumentDto {
  symbol: string
  name: string
  market: MarketCode
  currency: string
  lotSize: number
  tickSize: number
  tPlus: number
  inWatchlist: boolean
  liquidityMode: string
}

export interface LevelView {
  price: number | string
  volume: number
  orderCount: number
}

export interface QuoteView {
  symbol: string
  name: string
  market: string
  currency: string
  last: number | string
  changePct: number | string
  prevClose: number | string
  open: number | string
  high: number | string
  low: number | string
  volume: number
  turnover: number | string
  source: string
  stale: boolean
  timestampMs: number
  marketStatus: string
  bids: LevelView[]
  asks: LevelView[]
}

export interface OrderView {
  orderId: number
  accountId: string
  symbol: string
  side: SideCode
  orderType: OrderTypeCode
  price: number | string
  qty: number
  filledQty: number
  avgFillPrice: number | string
  status: string
  rejectReason: string | null
  isBot: number
  createdAtMs: number
  updatedAtMs: number
}

export interface OrderSubmitResponse {
  success: boolean
  rejectReason: string | null
  orderId: number
  symbol: string
  side: string
  orderType: string
  status: string
  qty: number
  filledQty: number
  avgFillPrice: number | string
  canceledQty: number
  resting: boolean
}

export interface PositionView {
  symbol: string
  name: string
  totalQty: number
  availableQty: number
  frozenQty: number
  avgCost: number | string
  lastPrice: number | string
  marketValue: number | string
  unrealizedPnl: number | string
  realizedPnl: number | string
  currency: string
}

export interface AccountSummary {
  accountId: string
  balances: Array<{ accountId: string; currency: string; available: number | string; frozen: number | string }>
  positions: PositionView[]
  totalEquityCny: number | string
  totalAvailableCny: number | string
  fxRates: Record<string, number | string>
}

export interface TradeRow {
  trade_id: number
  symbol: string
  buy_order_id: number
  sell_order_id: number
  price: string | number
  qty: number
  fee_buyer: string | number
  fee_seller: string | number
  executed_at: string
}

export interface BarItem {
  barTime: string
  timestamp: number
  open: number | string
  high: number | string
  low: number | string
  close: number | string
  volume: number
}

export interface SessionInfo {
  market: MarketCode
  status: string
  open: boolean
  zone: string
  evaluatedAtMs: number
}

export interface MarketStatusResponse {
  mode: 'MOCK' | 'LIVE'
  running: boolean
  lastPollDoneMs: number
  sources: Array<{
    source: string
    healthy: boolean
    consecutiveFailures: number
    lastSuccessMs: number
    lastError: string | null
    totalRequests: number
    totalSuccess: number
  }>
  sessions: Record<MarketCode, SessionInfo>
  runtime?: { ready: boolean; eventQueueSize: number }
  allowManualSettle?: boolean
}

export const MARKET_LABELS: Record<string, string> = {
  CN_A: 'A股',
  CN_ETF: 'ETF',
  HK: '港股',
  US: '美股',
}

export const STATUS_LABELS: Record<string, string> = {
  NEW: '已报',
  PARTIALLY_FILLED: '部成',
  FILLED: '已成',
  CANCELED: '已撤',
  REJECTED: '已拒',
  PENDING_NEW: '待报',
}

export const REJECT_LABELS: Record<string, string> = {
  INVALID_QTY: '委托数量无效',
  INVALID_LOT_SIZE: '买入数量须为整手（手数不匹配）',
  INVALID_PRICE: '委托价格无效',
  INVALID_TICK_SIZE: '价格不符合最小报价单位',
  PRICE_OUT_OF_LIMIT: '委托价超出涨跌停范围',
  MISSING_REF_PRICE_FOR_MARKET_BUY: '缺少参考价，市价买入暂不可用',
  INSUFFICIENT_FUNDS: '可用资金不足（含预估手续费）',
  INSUFFICIENT_AVAILABLE_POSITION: '可卖持仓不足（注意 T+1 锁仓或已冻结）',
  UNKNOWN_SYMBOL: '未注册的标的代码',
  NO_MARKET_RULE: '该市场规则未配置',
  FOK_UNFILLABLE: 'FOK 对手盘不足，已整单撤销',
  ORDER_NOT_FOUND: '订单不存在或已成交/撤单',
  DUPLICATE_ORDER_ID: '重复订单号',
}

export function rejectText(reason?: string | null): string {
  if (!reason) return ''
  return REJECT_LABELS[reason] || reason
}
