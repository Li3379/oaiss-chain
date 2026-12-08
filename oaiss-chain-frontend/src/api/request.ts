import axios, { type AxiosRequestConfig, type InternalAxiosRequestConfig, type AxiosResponse } from 'axios'
import { getAccessToken, getRefreshToken, clearTokens, isTokenExpired } from '../utils/auth'
import router from '../router'
import { ElMessage } from 'element-plus'
import type { ApiResponse, SpringPage } from '../types'
import { pinia, useAppStore } from '../store'
import { t } from '../i18n'

const RETRY_MAX_ATTEMPTS = 2
const RETRY_BASE_DELAY_MS = 1000
const REQUEST_TIMEOUT_MS = 15000
const SUCCESS_CODES = [200, 0]

// =========================================================================
// [DEFENSE-TRACE-HTTP-INTERCEPTOR]: 全局网络请求统一拦截器与异常容错中枢
// 职责：Token 自动静默续期、401/403/500 异常统一拦截、稳定兜底提示与重试机制
// =========================================================================
const TOKEN_REFRESH_FAILED_MESSAGE = 'Token refresh failed'
const INVALID_REFRESH_SESSION_MESSAGE = 'Refreshed session is invalid'
const LOGIN_EXPIRED_MESSAGE = 'Login session expired, please sign in again'
const REQUEST_FAILED_MESSAGE = 'Request failed'
const SERVER_ERROR_MESSAGE = 'Server error'
const FORBIDDEN_MESSAGE = 'You do not have permission to perform this action'

/**
 * 证书与业务刚性门禁错误码：HTTP 403 但语义是「业务门禁」而非通用「无权限」。
 *
 * 后端 CertificateGateService 对「无有效准入证书 / 无有效审核资格证」
 * 返回 403（而非 400，因为这是「没资格做这件事」而不是「参数写错」）。
 * 4012 为下市/信誉过低交易封杀门禁。
 * 但它们同时返回了带原因的中文说明——前端若按通用 403 处理，
 * 用户只会看到笼统的「无权限」，完全不知道具体门禁阻断原因。
 * 因此这些业务门禁码必须透传后端文案。
 */
const CERT_GATE_ERROR_CODES = new Set([7001, 7002, 4012])

/**
 * 认证类错误码（与后端 ErrorCode 同源）。
 *
 * - 2001 LOGIN_FAILED：用户名或密码错误（未锁定），HTTP 401，`data.remainingAttempts` 给出
 *   本请求人还能再试几次；第 5 次失败已使账号锁定，那一次后端直接返回 2018；
 * - 2018 LOGIN_LOCKED：账号被临时锁定，HTTP 429，`data.retryAfterMinutes` 给出剩余分钟；
 * - 2019 SESSION_REVOKED：会话已被全局吊销，HTTP 401。真实触发点只有三处：
 *   登出（AuthService#logout）、改密（AuthService#changePassword）、管理员删除账号
 *   （AdminUserService#deleteUser）——系统没有多端互踢机制，别写它；
 * - 2003 TOKEN_EXPIRED：令牌自然到期，HTTP 401；
 * - 1010 REQUEST_TOO_FREQUENT：限流，HTTP 400。所有带 `@RateLimit` 的端点都会抛它
 *   （登录 / 验证码 / Copilot 五项能力 / 企业推断 / 市场预测 / 通知 / 模板导入…），
 *   不是登录端点专有；拦截器一律渲染成频控提示，绝不拼进通用「操作失败」。
 *
 * 1010 与 2018 必须分开：前者是「请求太快，等服务端窗口」，后者是「密码错太多，等冷却」，
 * 等待时长来源不同，合并会让文案与实际原因对不上。
 */
const LOGIN_FAILED_CODE = 2001
const LOGIN_LOCKED_CODE = 2018
const SESSION_REVOKED_CODE = 2019
const TOKEN_EXPIRED_CODE = 2003
const REQUEST_TOO_FREQUENT_CODE = 1010

const NOT_FOUND_MESSAGE = 'Requested resource was not found'
const NETWORK_ERROR_MESSAGE = 'Network error, please check your connection'

// 后端参数校验失败时把字段级明细（ApiResponse.data 数组）拼进提示，
// 避免用户只看到泛化的「参数校验失败」却不知道错在哪个字段。
function composeErrorMessage(message: string | undefined | null, detail: unknown): string {
  let detailText = ''
  if (Array.isArray(detail)) {
    detailText = detail.map(String).join('；')
  } else if (typeof detail === 'string' && detail.trim()) {
    detailText = detail.trim()
  }
  return [message, detailText].filter(Boolean).join('：')
}

declare module 'axios' {
  interface AxiosRequestConfig {
    suppressErrorMessage?: boolean
  }

  interface InternalAxiosRequestConfig {
    __retryCount?: number
    suppressErrorMessage?: boolean
  }
}

interface PendingRequest {
  resolve: (token: string) => void
  reject: (reason?: unknown) => void
}

const request = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL,
  timeout: REQUEST_TIMEOUT_MS,
  headers: { 'Content-Type': 'application/json' },
})

let isRefreshing = false
let pendingRequests: PendingRequest[] = []
const appStore = useAppStore(pinia)

function onTokenRefreshed(newToken: string): void {
  pendingRequests.forEach(({ resolve }) => resolve(newToken))
  pendingRequests = []
}

function onTokenRefreshFailed(): void {
  pendingRequests.forEach(({ reject }) => reject(new Error(TOKEN_REFRESH_FAILED_MESSAGE)))
  pendingRequests = []
}

request.interceptors.request.use(async (config: InternalAxiosRequestConfig) => {
  // Normalize frontend paging params to backend Spring Data style.
  if (config.params) {
    const { pageNum, pageSize, ...rest } = config.params as Record<string, unknown>
    if (pageNum !== undefined || pageSize !== undefined) {
      config.params = {
        ...rest,
        ...(pageNum !== undefined && { page: pageNum }),
        ...(pageSize !== undefined && { size: pageSize }),
      }
    }
  }

  const token = getAccessToken()
  if (token) {
    if (isTokenExpired(token)) {
      const refreshToken = getRefreshToken()
      if (refreshToken && !isRefreshing) {
        isRefreshing = true
        try {
          const { data } = await axios.post<ApiResponse<{ accessToken: string; refreshToken: string }>>(
            `${import.meta.env.VITE_API_BASE_URL}/auth/refresh`,
            {},
            { headers: { 'Refresh-Token': refreshToken } },
          )
          const refreshed = appStore.login({
            accessToken: data.data!.accessToken,
            refreshToken: data.data!.refreshToken,
          })
          if (!refreshed) {
            throw new Error(INVALID_REFRESH_SESSION_MESSAGE)
          }
          onTokenRefreshed(data.data!.accessToken)
          config.headers.Authorization = `Bearer ${data.data!.accessToken}`
        } catch {
          onTokenRefreshFailed()
          clearTokens()
          appStore.logout()
          router.push('/login')
          return Promise.reject(new Error(LOGIN_EXPIRED_MESSAGE))
        } finally {
          isRefreshing = false
        }
      } else if (isRefreshing) {
        return new Promise<InternalAxiosRequestConfig>((resolve, reject) => {
          pendingRequests.push({
            resolve: (newToken: string) => {
              config.headers.Authorization = `Bearer ${newToken}`
              resolve(config)
            },
            reject,
          })
        })
      }
    } else {
      config.headers.Authorization = `Bearer ${token}`
    }
  }
  return config
})

interface TransformedPage<T> {
  items: T[]
  total: number
  page: number
  size: number
  totalPages: number
}

interface BusinessApiError<T = unknown> extends Error {
  businessCode: number
  payload: ApiResponse<T>
  response: AxiosResponse<ApiResponse<T>>
}

function createBusinessApiError<T>(response: AxiosResponse<ApiResponse<T>>): BusinessApiError<T> {
  const payload = response.data
  const error = new Error(payload.message || REQUEST_FAILED_MESSAGE) as BusinessApiError<T>
  error.name = 'BusinessApiError'
  error.businessCode = payload.code
  error.payload = payload
  error.response = response
  return error
}

/**
 * 二进制请求失败时，后端仍会返回 JSON 错误信封，但 axios 按 responseType 把它包成了 Blob。
 * 不解包的话 `data?.message` 永远是 undefined，所有 blob 调用都只能显示通用「服务器错误」，
 * 后端给的具体原因（如「模板只支持一份报告」）全部丢失。
 *
 * <p>解析失败一律回退到 null —— 错误提示不该因为响应体不是 JSON 而再抛一次异常。</p>
 */
async function unwrapBlobErrorPayload(
  response: AxiosResponse<ApiResponse<null>>,
): Promise<ApiResponse<null> | undefined> {
  const body = response.data as unknown
  if (typeof Blob === 'undefined' || !(body instanceof Blob)) {
    return body as ApiResponse<null> | undefined
  }
  try {
    const text = await body.text()
    return text ? (JSON.parse(text) as ApiResponse<null>) : undefined
  } catch {
    return undefined
  }
}

let lastShownErrorMessage = ''
let lastShownErrorTime = 0
const ERROR_DEDUP_INTERVAL_MS = 2000

function showDeduplicatedError(msg: string | null | undefined): void {
  const content = msg || SERVER_ERROR_MESSAGE
  const now = Date.now()
  if (content === lastShownErrorMessage && now - lastShownErrorTime < ERROR_DEDUP_INTERVAL_MS) {
    return // 2秒内相同错误不重复弹窗，消除并发请求失败带来的刷屏噪音
  }
  lastShownErrorMessage = content
  lastShownErrorTime = now
  ElMessage.error(content)
}

// 拦截器按运行时契约把 axios 响应剥壳为业务 data（调用侧 request.get<T> 即 Promise<T>）。
// axios 类型要求 fulfilled 返回 AxiosResponse，此处显式 any 保留既有调用体验。
request.interceptors.response.use(
  (response: AxiosResponse): any => {
    // 二进制响应没有 ApiResponse 信封：Blob 上 `.code` 是 undefined，
    // 若继续走下面的解构，会落进 reject 分支（模板下载永远失败）。
    // api/file.ts 的 downloadFile 因非测试零调用从未暴露此缺陷，本行同时修好它。
    if (response.config?.responseType === 'blob') return response.data
    const { code, message, data } = response.data as ApiResponse<unknown>
    if (SUCCESS_CODES.includes(code)) {
      // Transform Spring Data Page responses into the frontend paging shape.
      if (
        data &&
        typeof data === 'object' &&
        'content' in data &&
        Array.isArray((data as SpringPage<unknown>).content) &&
        'totalElements' in data
      ) {
        const page = data as SpringPage<unknown>
        return {
          items: page.content,
          total: page.totalElements,
          page: page.number ?? 0,
          size: page.size ?? 10,
          totalPages: page.totalPages ?? 0,
        } as TransformedPage<unknown>
      }
      return data
    }
    const config = response.config as AxiosRequestConfig
    if (!config?.suppressErrorMessage) {
      showDeduplicatedError(composeErrorMessage(message, data) || REQUEST_FAILED_MESSAGE)
    }
    return Promise.reject(createBusinessApiError(response as AxiosResponse<ApiResponse<unknown>>))
  },
  async (error) => {
    const config = error.config as InternalAxiosRequestConfig | undefined
    if (!config || (config.__retryCount ?? 0) >= RETRY_MAX_ATTEMPTS) {
      // Fall through to standard error handling.
    } else if (!error.response && (error.code === 'ECONNABORTED' || error.message?.includes('Network Error'))) {
      config.__retryCount = (config.__retryCount || 0) + 1
      await new Promise((resolve) => setTimeout(resolve, RETRY_BASE_DELAY_MS * config.__retryCount!))
      return request(config)
    }

    if (error.response) {
      const { status } = error.response as AxiosResponse<ApiResponse<null>>
      const data = await unwrapBlobErrorPayload(error.response)
      let msg = composeErrorMessage(data?.message, data?.data) || SERVER_ERROR_MESSAGE
      if (status === 502 || status === 503 || status === 504) {
        msg = '服务响应超时或正在启动中，请稍后刷新重试'
      }
      // 把已解包出的服务端原因挂到 error 上：blob 响应体的 text() 只能读一次，
      // unwrapBlobErrorPayload 已经消费掉了它，调用方（如 CarbonReportDetail 的导出）
      // 之后再也读不到 response.data.message。用 suppressErrorMessage 的调用方
      // 需要自己渲染原因，所以这里必须留一个可取的副本。
      ;(error as { serverMessage?: string }).serverMessage = msg

      const code = Number(data?.code)
      const isLoginRequest = error.config?.url?.includes('/auth/login') ?? false

      // 账号锁定（2018 / HTTP 429）：把剩余分钟数挂到 error 上，并直接给出「还需等待 N 分钟」。
      // 提前 return，避免继续落到通用文案分支重复弹窗。调用方（登录页）可读 error.retryAfterMinutes
      // 渲染常驻提示，2 秒就消失的 toast 不够。
      if (code === LOGIN_LOCKED_CODE) {
        const lockedPayload = data?.data as { retryAfterMinutes?: number } | null | undefined
        const retryAfterMinutes = lockedPayload?.retryAfterMinutes
        if (typeof retryAfterMinutes === 'number') {
          ;(error as { retryAfterMinutes?: number }).retryAfterMinutes = retryAfterMinutes
          if (!config?.suppressErrorMessage) {
            showDeduplicatedError(t('login.lockedWait', { minutes: retryAfterMinutes }))
          }
          return Promise.reject(error)
        }
      }

      if (status === 401) {
        if (!isLoginRequest) {
          onTokenRefreshFailed()
          clearTokens()
          appStore.logout()
          router.push('/login')
          // 同样是 401，原因不同文案不同：会话被吊销 / 自然过期 / 其余（含 2000 无凭证）
          if (code === SESSION_REVOKED_CODE) {
            showDeduplicatedError(t('login.sessionRevoked'))
          } else if (code === TOKEN_EXPIRED_CODE) {
            showDeduplicatedError(t('login.sessionExpired'))
          } else {
            showDeduplicatedError(t('login.invalidSession'))
          }
        } else {
          // 登录端点自身的 401：凭据错误（2001）。未锁定态必须把「还可再试 N 次」说出来，
          // 否则用户只知道「错了」，不知道离锁定还有几步；触发锁定的第 5 次后端直接给 2018/429，
          // 走上面的分支，因此这里不会出现「N=0」。
          const failedPayload = data?.data as { remainingAttempts?: number } | null | undefined
          const remainingAttempts = failedPayload?.remainingAttempts
          if (code === LOGIN_FAILED_CODE && typeof remainingAttempts === 'number') {
            ;(error as { remainingAttempts?: number }).remainingAttempts = remainingAttempts
            if (!config?.suppressErrorMessage) {
              showDeduplicatedError(
                remainingAttempts <= 1
                  ? t('login.lastAttempt')
                  : t('login.remainingAttempts', { remaining: remainingAttempts }),
              )
            }
          } else {
            showDeduplicatedError(msg)
          }
        }
      } else if (status === 403) {
        // 证书门禁：透传后端给出的具体原因（含吊销/过期说明），
        // 其余 403 仍用通用「无权限」文案，避免泄露内部细节。
        // 调用方声明 suppressErrorMessage 时一律不弹全局 toast，
        // 由调用方自己把 reason 渲染到就近位置（AI 面板即此场景）。
        if (!config?.suppressErrorMessage) {
          if (CERT_GATE_ERROR_CODES.has(code) && msg) {
            showDeduplicatedError(msg)
          } else {
            showDeduplicatedError(FORBIDDEN_MESSAGE)
          }
        }
      } else if (status === 404) {
        if (!config?.suppressErrorMessage) {
          showDeduplicatedError(NOT_FOUND_MESSAGE)
        }
      } else if (code === REQUEST_TOO_FREQUENT_CODE) {
        // 频控（1010）一律走「等一会儿」口径，与登录端点共用同一个键。
        //
        // <p><b>为什么不能落到通用分支（缺陷本体）：</b>通用分支会把后端原因原样透传，
        // 而 1010 的后端原因本身就是「请求过于频繁，请稍后再试」——一个「稍后再试」的建议。
        // 调用方再叠一句「操作失败，请稍后重试」，同一屏里就出现「失败」与「稍后再试」并存，
        // 用户据此以为系统坏了。频控不是故障，不该借用失败文案。</p>
        //
        // <p><b>为什么不用后端原因、也不用 Retry-After 拼秒数：</b>前端文案必须走 i18n，
        // 而现有词条里没有带时间占位符且语义为「频控」的键（{@code login.lockedWait} 是
        // 「密码错误次数过多」，套上来会把「点太快」说成「密码错太多」）。宁可给中性措辞，
        // 也不编造一个秒数，更不新增词条。</p>
        ;(error as { rateLimited?: boolean }).rateLimited = true
        if (!config?.suppressErrorMessage) {
          showDeduplicatedError(t('login.tooFrequent'))
        }
      } else if (!config?.suppressErrorMessage) {
        showDeduplicatedError(msg)
      }
    } else if (!config?.suppressErrorMessage) {
      showDeduplicatedError(NETWORK_ERROR_MESSAGE)
    }
    return Promise.reject(error)
  },
)

export default request
