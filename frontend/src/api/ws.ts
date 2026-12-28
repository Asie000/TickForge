import { getApiToken, toBase64Url } from './auth'
import type { OrderView, QuoteView } from '@/types'

type Handler = (data: any) => void
type StatusHandler = (connected: boolean) => void

/**
 * 原生 WebSocket 客户端：自动重连（指数退避）、心跳保活、重连后自动恢复订阅、订阅去重合并。
 * on / onStatus 均返回解绑函数，并支持 off / offStatus 显式移除监听，防止组件重复挂载导致监听器堆积。
 */
export class MarketSocket {
  private ws: WebSocket | null = null
  private url: string
  private shouldRun = false
  private reconnectDelay = 1000
  private reconnectTimer: number | null = null
  private heartbeatTimer: number | null = null
  private desiredSymbols: string[] = []
  private subscribedKey = ''
  private handlers: Record<string, Handler[]> = {}
  private statusHandlers: StatusHandler[] = []

  constructor() {
    if (import.meta.env.VITE_WS_URL) {
      this.url = import.meta.env.VITE_WS_URL
    } else {
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
      this.url = `${proto}//${window.location.host}/ws/market`
    }
  }

  /** 注册消息监听，返回清理函数供组件卸载时调用 */
  on(type: string, fn: Handler): () => void {
    if (!this.handlers[type]) this.handlers[type] = []
    if (!this.handlers[type].includes(fn)) this.handlers[type].push(fn)
    return () => this.off(type, fn)
  }

  off(type: string, fn?: Handler): void {
    const list = this.handlers[type]
    if (!list) return
    if (!fn) {
      delete this.handlers[type]
      return
    }
    const idx = list.indexOf(fn)
    if (idx >= 0) list.splice(idx, 1)
    if (list.length === 0) delete this.handlers[type]
  }

  onStatus(fn: StatusHandler): () => void {
    if (!this.statusHandlers.includes(fn)) this.statusHandlers.push(fn)
    return () => this.offStatus(fn)
  }

  offStatus(fn: StatusHandler): void {
    const idx = this.statusHandlers.indexOf(fn)
    if (idx >= 0) this.statusHandlers.splice(idx, 1)
  }

  connect() {
    this.shouldRun = true
    this.openSocket()
  }

  private openSocket() {
    if (!this.shouldRun) return
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) return
    try {
      // 浏览器 WebSocket 不支持自定义请求头，令牌经 Sec-WebSocket-Protocol 子协议 tf-token.<base64url> 传递
      const token = getApiToken()
      this.ws = token
        ? new WebSocket(this.url, ['tickforge', `tf-token.${toBase64Url(token)}`])
        : new WebSocket(this.url)
    } catch {
      this.scheduleReconnect()
      return
    }

    this.ws.onopen = () => {
      this.reconnectDelay = 1000
      this.subscribedKey = '' // 强制重发订阅
      this.syncSubscriptions()
      this.startHeartbeat()
      ;[...this.statusHandlers].forEach((fn) => fn(true))
    }

    this.ws.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data as string)
        const list = this.handlers[msg.type]
        if (list) [...list].forEach((fn) => fn(msg.data))
        const anyList = this.handlers['*']
        if (anyList) [...anyList].forEach((fn) => fn(msg))
      } catch {
        // 忽略非 JSON 帧
      }
    }

    this.ws.onclose = () => {
      this.stopHeartbeat()
      ;[...this.statusHandlers].forEach((fn) => fn(false))
      this.scheduleReconnect()
    }

    this.ws.onerror = () => {
      try {
        this.ws?.close()
      } catch {
        // ignore
      }
    }
  }

  private startHeartbeat() {
    this.stopHeartbeat()
    this.heartbeatTimer = window.setInterval(() => {
      if (this.ws && this.ws.readyState === WebSocket.OPEN) {
        this.ws.send(JSON.stringify({ type: 'PING' }))
      }
    }, 20_000)
  }

  private stopHeartbeat() {
    if (this.heartbeatTimer !== null) {
      window.clearInterval(this.heartbeatTimer)
      this.heartbeatTimer = null
    }
  }

  private scheduleReconnect() {
    if (!this.shouldRun || this.reconnectTimer !== null) return
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null
      this.reconnectDelay = Math.min(15_000, this.reconnectDelay * 2)
      this.openSocket()
    }, this.reconnectDelay)
  }

  /**
   * 设置希望订阅的标的集合；与当前服务端订阅不同时发送 replace 全量同步
   */
  setSymbols(symbols: string[]) {
    const normalized = Array.from(new Set(symbols.map((s) => s.toUpperCase()))).sort()
    this.desiredSymbols = normalized
    this.syncSubscriptions()
  }

  private syncSubscriptions() {
    const key = this.desiredSymbols.join(',')
    if (key === this.subscribedKey) return
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify({ type: 'SUBSCRIBE', replace: true, symbols: this.desiredSymbols }))
      this.subscribedKey = key
    }
  }

  disconnect() {
    this.shouldRun = false
    this.stopHeartbeat()
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
    this.ws?.close()
    this.ws = null
  }
}
