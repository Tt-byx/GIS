/**
 * axios 实例（04 §3 api/http.js）。api 层只发请求、拆统一响应包装，不做业务（§3.1）。
 * 统一包装结构与错误码见 03 §2.2 / 05 §4；前端按 code 分支处理（C-34），禁止 msg 文本匹配。
 */
import axios from 'axios'
import { API_BASE, TIMEOUT } from '@/config'

const http = axios.create({
  baseURL: API_BASE,
  timeout: TIMEOUT.default,
})

/** 登录令牌的本地存储键（与 stores/authStore 保持一致）。 */
export const TOKEN_KEY = 'gis_token'

let unauthorizedHandler = null

/**
 * 注册"登录失效"回调：收到 1005 时由外层清空登录态并回到登录页。
 * 放在这里是为了避免 http 层直接依赖 pinia store（会形成循环引用）。
 * @param {() => void} handler
 */
export function setUnauthorizedHandler(handler) {
  unauthorizedHandler = handler
}

// 请求带上令牌（登录/注册接口本身不需要，但带上也无害）
http.interceptors.request.use((config) => {
  const token = localStorage.getItem(TOKEN_KEY)
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

/** 1005 = 登录失效：清本地令牌并通知外层。 */
function checkAuthError(err) {
  if (err && err.code === 1005) {
    localStorage.removeItem(TOKEN_KEY)
    if (unauthorizedHandler) {
      unauthorizedHandler()
    }
  }
  return err
}

/**
 * 业务错误对象（携带 code/msg/traceId，供 modules 层按 C-34 分支处理）。
 */
export class ApiError extends Error {
  /**
   * @param {number} code 错误码（05 §4 主表）
   * @param {string} msg 中文提示（后端逐字返回）
   * @param {string} traceId 12 位链路标识
   */
  constructor(code, msg, traceId) {
    super(msg)
    this.name = 'ApiError'
    this.code = code
    this.traceId = traceId
  }
}

// 响应拆包：code===0 返回 data；非 0 抛 ApiError（A-01：失败时 data 必为 null）
http.interceptors.response.use(
  (response) => {
    const body = response.data
    if (!body || typeof body.code === 'undefined') {
      // 文件流等非统一包装响应（API-07）原样透传
      return response
    }
    if (body.code !== 0) {
      throw new ApiError(body.code, body.msg, body.traceId)
    }
    return body.data
  },
  (error) => {
    const body = error.response && error.response.data

    // responseType:'blob'（如 API-07 导出）时，后端返回的 JSON 错误也会被包成 Blob，
    // 直接读 body.code 取不到，会退化成“请求失败”。先解出文本再判 code（03 §9 错误表）。
    if (typeof Blob !== 'undefined' && body instanceof Blob) {
      return body.text().then((text) => {
        let json = null
        try {
          json = JSON.parse(text)
        } catch {
          // 非 JSON（如真的二进制/纯文本错误），保留原始错误
        }
        if (json && typeof json.code !== 'undefined') {
          throw checkAuthError(new ApiError(json.code, json.msg, json.traceId))
        }
        throw error
      })
    }

    if (body && typeof body.code !== 'undefined') {
      throw checkAuthError(new ApiError(body.code, body.msg, body.traceId))
    }
    throw error
  },
)

export default http
