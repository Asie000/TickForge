export function toNum(v: number | string | null | undefined): number {
  const n = Number(v)
  return Number.isFinite(n) ? n : 0
}

export function priceDigits(tick: number | string | undefined, market?: string): number {
  const t = toNum(tick)
  if (t > 0 && t < 0.005) return 3
  if (t > 0 && t < 0.05) return 3
  if (market === 'CN_ETF') return 3
  return 2
}

export function fmtPrice(v: number | string | undefined, digits = 2): string {
  if (v === undefined || v === null) return '--'
  return toNum(v).toFixed(digits)
}

export function fmtPct(v: number | string | undefined, withSign = true): string {
  const n = toNum(v)
  const sign = withSign && n > 0 ? '+' : ''
  return `${sign}${n.toFixed(2)}%`
}

export function fmtMoney(v: number | string | undefined, digits = 2): string {
  const n = toNum(v)
  return n.toLocaleString('zh-CN', { minimumFractionDigits: digits, maximumFractionDigits: digits })
}

export function fmtCompact(v: number | string | undefined): string {
  const n = toNum(v)
  const abs = Math.abs(n)
  if (abs >= 1e8) return `${(n / 1e8).toFixed(2)}亿`
  if (abs >= 1e4) return `${(n / 1e4).toFixed(1)}万`
  return n.toFixed(0)
}

export function changeClass(v: number | string | undefined, upIsRed = true): string {
  const n = toNum(v)
  if (n > 0) return upIsRed ? 'text-rose-500' : 'text-emerald-400'
  if (n < 0) return upIsRed ? 'text-emerald-400' : 'text-rose-500'
  return 'text-slate-300'
}

export function formatClock(ms: number | string | undefined): string {
  if (!ms) return '--'
  const d = new Date(ms)
  const pad = (x: number) => String(x).padStart(2, '0')
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

/**
 * 与后端 toEpochMs 规则保持一致，计算 K 线桶时间戳（确保 updateData 精确命中已有柱）
 */
export function bucketTimestamp(ts: number, interval: string, market: string): number {
  const tz = market === 'US' ? 'America/New_York' : market === 'HK' ? 'Asia/Hong_Kong' : 'Asia/Shanghai'
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: tz,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).formatToParts(new Date(ts))
  const get = (type: string) => parts.find((p) => p.type === type)?.value || '00'
  const dateStr = `${get('year')}-${get('month')}-${get('day')}`
  const shanghai = new Date(`${dateStr}T00:00:00+08:00`).getTime()
  if (interval === '1d') return shanghai
  const hour = get('hour') === '24' ? '00' : get('hour')
  const min = interval === '5m' ? String(Math.floor(Number(get('minute')) / 5) * 5).padStart(2, '0') : get('minute')
  return shanghai + Number(hour) * 3_600_000 + Number(min) * 60_000
}

export function parseDbTime(str: string): number {
  // SQLite datetime('now','localtime') -> 'yyyy-MM-dd HH:mm:ss'
  if (!str) return Date.now()
  return new Date(str.replace(' ', 'T')).getTime()
}
