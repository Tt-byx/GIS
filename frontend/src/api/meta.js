/**
 * 字典接口（API-01，03 §3）。api 层只发请求（04 §3.1）。
 * 前端启动时请求一次并缓存于调用方状态，会话内不重复请求（03 §3 缓存约定）。
 */
import http from './http'

/**
 * 字典与地图令牌（GET /api/v1/meta/dict）。
 * @returns {Promise<{categories: Array<{l1: string, l1Name: string, color: string, children: Array<{l2: string, l2Name: string, lifeCircle: number | null}>}>, districts: Array<{code: string, name: string}>, streets: Array<{code: string, name: string, districtCode: string}>, tiandituToken: string, dataDate: string}>}
 */
export async function fetchDict() {
  const data = await http.get('/meta/dict')
  return data
}
