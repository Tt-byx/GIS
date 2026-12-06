/**
 * 登录态（token + 用户信息），本地持久化，刷新后仍保持。
 * 与 api/http.js 的 TOKEN_KEY 必须一致。
 */
import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { login as apiLogin, register as apiRegister, logout as apiLogout } from '@/api/auth'

const TOKEN_KEY = 'gis_token'
const USER_KEY = 'gis_user'

function readUser() {
  try {
    return JSON.parse(localStorage.getItem(USER_KEY) || 'null')
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem(TOKEN_KEY) || '')
  const user = ref(readUser())

  const isLoggedIn = computed(() => Boolean(token.value))
  const displayName = computed(() => user.value?.realName || user.value?.username || '用户')
  const initial = computed(() => (displayName.value || 'U').slice(0, 1).toUpperCase())

  /**
   * 登录并落地 token。
   * @param {string} username
   * @param {string} password
   */
  async function login(username, password) {
    const data = await apiLogin({ username, password })
    token.value = data.token
    user.value = data.user
    localStorage.setItem(TOKEN_KEY, data.token)
    localStorage.setItem(USER_KEY, JSON.stringify(data.user))
    return data.user
  }

  /** 注册（不自动登录，由调用方切回登录表单） */
  function register(username, password, realName) {
    return apiRegister({ username, password, realName })
  }

  /** 退出：先通知服务端删令牌，再清本地 */
  async function logout() {
    try {
      await apiLogout()
    } catch {
      // 服务端不可达也允许退出，本地清干净即可
    }
    clear()
  }

  function clear() {
    token.value = ''
    user.value = null
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  }

  return { token, user, isLoggedIn, displayName, initial, login, register, logout, clear }
})
