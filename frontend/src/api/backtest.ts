import { http } from './market'

export interface ParamSpec {
  key: string
  label: string
  type: 'int' | 'double' | 'select'
  defaultValue: number | string
  min: number
  max: number
  step: number
  options: string[] | null
}

export interface StrategyMeta {
  name: string
  label: string
  paramSpecs: ParamSpec[]
}

export interface BacktestSummary {
  strategy: string
  strategyLabel: string
  symbol: string
  interval: string
  currency: string
  startDate: string
  endDate: string
  initialCapital: number | string
  finalEquity: number | string
  totalReturnPct: number | string
  benchmarkReturnPct: number | string
  excessReturnPct: number | string
  annualizedReturnPct: number | string
  maxDrawdownPct: number | string
  sharpeRatio: number | string | null
  winRatePct: number | string | null
  profitLossRatio: number | string | null
  tradeCount: number
  closedTrades: number
  rejectedOrders: number
  barsCount: number
}

export interface EquityPoint {
  barTime: string
  timestamp: number
  equity: number | string
  benchmark: number | string
  drawdownPct: number | string
}

export interface BacktestTrade {
  barTime: string
  timestampMs: number
  side: string
  price: number | string
  qty: number
  fee: number | string
  realizedPnl: number | string | null
  reason: string
}

export interface BacktestBar {
  barTime: string
  timestampMs: number
  open: number | string
  high: number | string
  low: number | string
  close: number | string
  volume: number
}

export interface BacktestResult {
  runId: number | null
  summary: BacktestSummary
  params: Record<string, any>
  equityCurve: EquityPoint[]
  trades: BacktestTrade[]
  bars: BacktestBar[]
}

export interface OptimizeItem {
  params: Record<string, any>
  summary: BacktestSummary
}

export interface BacktestRunRow {
  id: number
  strategy_name: string
  symbol: string
  interval: string
  start_date: string
  end_date: string
  initial_capital: string
  final_equity: string
  total_return_pct: string
  max_drawdown_pct: string
  sharpe_ratio: string | null
  win_rate_pct: string | null
  created_at: string
}

export async function getStrategies(): Promise<StrategyMeta[]> {
  return (await http.get('/api/backtest/strategies')).data
}

export async function runBacktest(payload: Record<string, any>): Promise<BacktestResult> {
  return (await http.post('/api/backtest/run', payload, { timeout: 60_000 })).data
}

export async function optimizeBacktest(payload: Record<string, any>): Promise<OptimizeItem[]> {
  return (await http.post('/api/backtest/optimize', payload, { timeout: 120_000 })).data
}

export async function getBacktestRuns(limit = 15): Promise<BacktestRunRow[]> {
  return (await http.get('/api/backtest/runs', { params: { limit } })).data
}

export async function getBacktestRunDetail(id: number): Promise<BacktestResult> {
  return (await http.get(`/api/backtest/runs/${id}`)).data
}

export async function deleteBacktestRun(id: number): Promise<{ ok: boolean; id: number }> {
  return (await http.delete(`/api/backtest/runs/${id}`)).data
}
