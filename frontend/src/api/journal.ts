import { http } from './market'

export interface JournalEntry {
  id: number
  tradeId: number | null
  symbol: string
  direction: 'BUY' | 'SELL'
  price: number | string
  qty: number
  tradeDate: string
  thesis: string | null
  emotionTag: string | null
  reviewNote: string | null
  createdAt: string
}

export interface RoundTrip {
  symbol: string
  openEntryId: number
  closeEntryId: number | null
  buyTime: string
  sellTime: string
  buyPrice: number | string
  sellPrice: number | string
  qty: number
  pnl: number | string
  openEmotionTag: string
  closeEmotionTag: string | null
  thesis: string | null
  reviewNote: string | null
}

export interface EmotionStat {
  tag: string
  entryCount: number
  closedCount: number
  winCount: number
  winRatePct: number | string | null
  totalPnl: number | string
  profitLossRatio: number | string | null
}

export interface JournalStats {
  totalEntries: number
  taggedEntries: number
  reviewedEntries: number
  closedCount: number
  overallWinRatePct: number | string | null
  totalRealizedPnl: number | string
  emotionTagOptions: string[]
  emotionStats: EmotionStat[]
  losingRoundTrips: RoundTrip[]
  recentRoundTrips: RoundTrip[]
}

export async function getJournalEntries(symbol?: string, emotionTag?: string): Promise<JournalEntry[]> {
  return (await http.get('/api/journal', { params: { symbol, emotionTag, limit: 500 } })).data
}

export async function createJournalEntry(payload: Partial<JournalEntry>): Promise<JournalEntry> {
  return (await http.post('/api/journal', payload)).data
}

export async function updateJournalEntry(id: number, payload: Partial<JournalEntry>): Promise<JournalEntry> {
  return (await http.put(`/api/journal/${id}`, payload)).data
}

export async function deleteJournalEntry(id: number): Promise<void> {
  await http.delete(`/api/journal/${id}`)
}

export async function getJournalStats(): Promise<JournalStats> {
  return (await http.get('/api/journal/stats')).data
}

export async function syncJournalTrades(): Promise<{ inserted: number; skipped: number }> {
  return (await http.post('/api/journal/sync')).data
}

export async function previewDailyReport(date?: string): Promise<{ date: string; markdown: string }> {
  return (await http.get('/api/journal/review/daily', { params: { date } })).data
}

export async function saveDailyReport(date?: string): Promise<{ date: string; markdown: string; savedPath: string }> {
  return (await http.post('/api/journal/review/save', null, { params: { date } })).data
}

/** 携带 Token 请求头下载日报，替代 window.open 裸开 URL */
export async function downloadDailyReport(date: string): Promise<void> {
  const resp = await http.get('/api/journal/review/export', {
    params: { date },
    responseType: 'blob',
    timeout: 30_000,
  })
  const blob = new Blob([resp.data], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `tickforge-review-${date}.md`
  document.body.appendChild(a)
  a.click()
  a.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}
