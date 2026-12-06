/**
 * 用户认证接口（api 层：只发请求与拆包）。
 * 后端：POST /api/v1/auth/register | /login | /logout，GET /me
 */
import http from './http'

/**
 * 注册
 * @param {{username: string, password: string, realName?: string}} params
 * @returns {Promise<object>} 用户信息
 */
export function register(params) {
  return http.post('/auth/register', params, { timeout: 15000 })
}

/**
 * 登录
 * @param {{username: string, password: string}} params
 * @returns {Promise<{token: string, user: object}>}
 */
export function login(params) {
  return http.post('/auth/login', params, { timeout: 15000 })
}

/** 当前登录用户 */
export function fetchMe() {
  return http.get('/auth/me')
}

/** 退出登录（服务端删除令牌） */
export function logout() {
  return http.post('/auth/logout')
}
