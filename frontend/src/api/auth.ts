const STORAGE_KEY = 'tf_api_token'
let memoryToken = ''
let pendingPrompt: Promise<string> | null = null

/**
 * 读取 API Token：优先构建期 VITE_API_TOKEN，其次内存/sessionStorage/localStorage。
 * 令牌仅存于浏览器存储，永不拼进 URL 查询参数。
 */
export function getApiToken(): string {
  if (import.meta.env.VITE_API_TOKEN) return String(import.meta.env.VITE_API_TOKEN).trim()
  if (memoryToken) return memoryToken
  try {
    return sessionStorage.getItem(STORAGE_KEY) || localStorage.getItem(STORAGE_KEY) || ''
  } catch {
    return ''
  }
}

export function setApiToken(token: string, remember = false): void {
  memoryToken = token.trim()
  try {
    if (memoryToken) sessionStorage.setItem(STORAGE_KEY, memoryToken)
    else sessionStorage.removeItem(STORAGE_KEY)
    if (remember && memoryToken) localStorage.setItem(STORAGE_KEY, memoryToken)
    else localStorage.removeItem(STORAGE_KEY)
  } catch {
    // 隐私模式下 localStorage 不可用则退化为仅内存保存
  }
}

/**
 * 401 时弹出一次令牌输入框；并发多个请求同时收到 401 共享同一次输入，避免弹窗轰炸。
 */
export function promptForApiToken(): Promise<string> {
  if (!pendingPrompt) {
    pendingPrompt = Promise.resolve()
      .then(() => {
        const input = window.prompt('服务端已启用 API Token，请输入访问令牌（留空取消）：')
        const token = input ? input.trim() : ''
        if (token) setApiToken(token)
        return token
      })
      .finally(() => {
        pendingPrompt = null
      })
  }
  return pendingPrompt
}

/**
 * base64url 编码（无 '=' padding），确保生成的子协议字符串符合 HTTP token 字符集。
 */
export function toBase64Url(text: string): string {
  const bytes = new TextEncoder().encode(text)
  let binary = ''
  for (const b of bytes) binary += String.fromCharCode(b)
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}
