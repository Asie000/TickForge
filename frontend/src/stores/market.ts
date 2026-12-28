import { defineStore } from 'pinia'
import { computed, reactive, ref } from 'vue'
import { getInstruments, getMarketStatus, getQuotes, setFeedMode } from '@/api/market'
import { MarketSocket } from '@/api/ws'
import type { InstrumentDto, MarketCode, MarketStatusResponse, QuoteView, SessionInfo } from '@/types'

export const marketSocket = new MarketSocket()

export const useMarketStore = defineStore('market', () => {
  const instruments = ref<InstrumentDto[]>([])
  const quotes = reactive<Record<string, QuoteView>>({})
  const selectedSymbol = ref(localStorage.getItem('tf_selected_symbol') || '600519.SH')
  const feedMode = ref<'MOCK' | 'LIVE'>('MOCK')
  const sessions = reactive<Partial<Record<MarketCode, SessionInfo>>>({})
  const sources = ref<MarketStatusResponse['sources']>([])
  const allowManualSettle = ref(false)
  const wsConnected = ref(false)
  const initialized = ref(false)
  const upIsRed = ref(localStorage.getItem('tf_up_is_red') !== 'false')
  let booted = false

  const selectedInstrument = computed(() => instrumentBySymbol(selectedSymbol.value))
  const selectedQuote = computed(() => quotes[selectedSymbol.value] || null)

  function instrumentBySymbol(symbol: string): InstrumentDto | undefined {
    return instruments.value.find((i) => i.symbol === symbol)
  }

  function selectSymbol(symbol: string) {
    selectedSymbol.value = symbol.toUpperCase()
    localStorage.setItem('tf_selected_symbol', selectedSymbol.value)
  }

  function toggleUpColor() {
    upIsRed.value = !upIsRed.value
    localStorage.setItem('tf_up_is_red', String(upIsRed.value))
  }

  function applyQuotes(list: QuoteView[]) {
    if (!Array.isArray(list)) return
    for (const q of list) {
      quotes[q.symbol] = q
    }
  }

  async function refreshQuotesRest() {
    try {
      const list = await getQuotes()
      applyQuotes(list)
    } catch {
      // 后端短暂重启时静默跳过，WS 会自动恢复
    }
  }

  async function refreshStatus() {
    try {
      const st: MarketStatusResponse = await getMarketStatus()
      feedMode.value = st.mode
      sources.value = st.sources
      Object.assign(sessions, st.sessions)
      allowManualSettle.value = Boolean(st.allowManualSettle)
    } catch {
      // ignore transient network error
    }
  }

  async function changeFeedMode(mode: 'MOCK' | 'LIVE') {
    const st = await setFeedMode(mode)
    feedMode.value = st.mode
    sources.value = st.sources
    Object.assign(sessions, st.sessions)
  }

  async function reloadInstruments() {
    instruments.value = await getInstruments()
    syncWsSymbols()
  }

  function syncWsSymbols() {
    marketSocket.setSymbols(instruments.value.map((i) => i.symbol))
  }

  async function boot() {
    if (booted) return
    booted = true
    marketSocket.onStatus((connected) => {
      wsConnected.value = connected
      if (connected) syncWsSymbols()
    })
    marketSocket.on('QUOTES', (data: QuoteView[]) => applyQuotes(data))
    marketSocket.connect()

    instruments.value = await getInstruments()
    syncWsSymbols()
    if (!instruments.value.find((i) => i.symbol === selectedSymbol.value)) {
      selectedSymbol.value = instruments.value[0]?.symbol || '600519.SH'
    }
    await Promise.all([refreshQuotesRest(), refreshStatus()])
    initialized.value = true

    window.setInterval(refreshStatus, 10_000)
    // WS 断开期间用 REST 兜底刷新行情，保证页面永远不卡死
    window.setInterval(() => {
      if (!wsConnected.value) refreshQuotesRest()
    }, 3000)
  }

  return {
    instruments,
    quotes,
    selectedSymbol,
    selectedInstrument,
    selectedQuote,
    feedMode,
    sessions,
    sources,
    allowManualSettle,
    wsConnected,
    initialized,
    upIsRed,
    instrumentBySymbol,
    selectSymbol,
    toggleUpColor,
    reloadInstruments,
    changeFeedMode,
    refreshStatus,
    boot,
  }
})
