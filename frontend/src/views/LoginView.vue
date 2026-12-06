<template>
  <div class="login-page">
    <section class="brand-side">
      <div class="brand-logo">W</div>
      <h1 class="brand-title">武汉市三区<br />公共服务设施分析平台</h1>
      <p class="brand-sub">青山 · 武昌 · 汉阳 ｜ 五类设施空间查询与可达性分析</p>

      <ul class="brand-points">
        <li><span class="dot dot-edu"></span>五类设施覆盖 36 个街道，支持空间查询与专题制图</li>
        <li><span class="dot dot-med"></span>路网服务区与 2SFCA 可达性分析</li>
        <li><span class="dot dot-cul"></span>统计报表与成果导出</li>
      </ul>

      <div class="brand-foot">WebGIS 课程设计 · 2026</div>
    </section>

    <section class="form-side">
      <div class="form-card">
        <div class="switch-row">
          <button
            type="button"
            class="switch-btn"
            :class="{ active: mode === 'login' }"
            @click="switchMode('login')"
          >
            登录
          </button>
          <button
            type="button"
            class="switch-btn"
            :class="{ active: mode === 'register' }"
            @click="switchMode('register')"
          >
            注册
          </button>
        </div>

        <h2 class="form-title">{{ mode === 'login' ? '欢迎回来' : '创建账号' }}</h2>
        <p class="form-tip">
          {{ mode === 'login' ? '登录后可使用地图查询与空间分析功能' : '用户名 3–32 位字母、数字或下划线' }}
        </p>

        <form class="form-body" @submit.prevent="submit">
          <label class="field">
            <span class="field-label">用户名</span>
            <input
              v-model.trim="form.username"
              class="field-input"
              type="text"
              autocomplete="username"
              placeholder="请输入用户名"
              maxlength="32"
            />
          </label>

          <label v-if="mode === 'register'" class="field">
            <span class="field-label">显示名<span class="field-optional">（可选）</span></span>
            <input
              v-model.trim="form.realName"
              class="field-input"
              type="text"
              placeholder="例如：张三"
              maxlength="32"
            />
          </label>

          <label class="field">
            <span class="field-label">密码</span>
            <input
              v-model="form.password"
              class="field-input"
              type="password"
              autocomplete="current-password"
              placeholder="请输入密码"
              maxlength="64"
            />
          </label>

          <label v-if="mode === 'register'" class="field">
            <span class="field-label">确认密码</span>
            <input
              v-model="form.confirm"
              class="field-input"
              type="password"
              placeholder="再输入一次密码"
              maxlength="64"
            />
          </label>

          <div v-if="errorText" class="msg msg-error">{{ errorText }}</div>
          <div v-if="successText" class="msg msg-success">{{ successText }}</div>

          <button type="submit" class="submit-btn" :disabled="loading">
            {{ loading ? '处理中…' : mode === 'login' ? '登录' : '注册' }}
          </button>
        </form>

        <p class="form-foot">
          {{ mode === 'login' ? '还没有账号？' : '已有账号？' }}
          <button type="button" class="link-btn" @click="switchMode(mode === 'login' ? 'register' : 'login')">
            {{ mode === 'login' ? '立即注册' : '去登录' }}
          </button>
        </p>
      </div>
    </section>
  </div>
</template>

<script setup>
import { reactive, ref } from 'vue'
import { useAuthStore } from '@/stores/authStore'

const emit = defineEmits(['success'])
const auth = useAuthStore()

const mode = ref('login')
const loading = ref(false)
const errorText = ref('')
const successText = ref('')
const form = reactive({ username: '', password: '', confirm: '', realName: '' })

function switchMode(next) {
  mode.value = next
  errorText.value = ''
  successText.value = ''
  form.password = ''
  form.confirm = ''
}

function validate() {
  if (!/^[A-Za-z0-9_]{3,32}$/.test(form.username)) {
    return '用户名需为 3–32 位字母、数字或下划线'
  }
  if (!form.password || form.password.length < 6) {
    return '密码至少 6 位'
  }
  if (mode.value === 'register' && form.password !== form.confirm) {
    return '两次输入的密码不一致'
  }
  return ''
}

async function submit() {
  if (loading.value) {
    return
  }
  errorText.value = ''
  successText.value = ''
  const invalid = validate()
  if (invalid) {
    errorText.value = invalid
    return
  }
  loading.value = true
  try {
    if (mode.value === 'login') {
      await auth.login(form.username, form.password)
      emit('success')
    } else {
      await auth.register(form.username, form.password, form.realName)
      successText.value = '注册成功，请用新账号登录'
      mode.value = 'login'
      form.password = ''
      form.confirm = ''
    }
  } catch (e) {
    errorText.value = e && e.message ? e.message : '操作失败，请稍后重试'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  display: flex;
  height: 100vh;
  background: #f6f4fb;
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Microsoft YaHei", sans-serif;
}

/* 左侧品牌区：深紫块 + 色点，不用渐变，靠纯色分区 */
.brand-side {
  width: 44%;
  min-width: 360px;
  padding: 56px 52px 36px;
  background: #3f2a72;
  color: #f4f1fb;
  display: flex;
  flex-direction: column;
  position: relative;
}
.brand-logo {
  width: 44px;
  height: 44px;
  border-radius: 10px;
  background: #7c3aed;
  color: #ffffff;
  font-size: 20px;
  font-weight: 600;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 26px;
}
.brand-title {
  margin: 0;
  font-size: 27px;
  line-height: 1.45;
  font-weight: 600;
  letter-spacing: 0.5px;
}
.brand-sub {
  margin: 14px 0 0;
  font-size: 13px;
  color: #c9bdf0;
  letter-spacing: 0.3px;
}
.brand-points {
  list-style: none;
  margin: 40px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.brand-points li {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  color: #ded6f7;
}
.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex: none;
}
.dot-edu { background: #a78bfa; }
.dot-med { background: #34d399; }
.dot-cul { background: #fbbf24; }
.brand-foot {
  margin-top: auto;
  font-size: 12px;
  color: #8f82bb;
  letter-spacing: 0.6px;
}

/* 右侧表单区 */
.form-side {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}
.form-card {
  width: 100%;
  max-width: 372px;
  background: #ffffff;
  border: 0.5px solid #e8e3f5;
  border-radius: 14px;
  padding: 26px 28px 22px;
}
.switch-row {
  display: flex;
  gap: 6px;
  background: #f3f0fa;
  border-radius: 9px;
  padding: 4px;
  margin-bottom: 22px;
}
.switch-btn {
  flex: 1;
  height: 30px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: #6b6382;
  font-size: 13px;
  cursor: pointer;
  transition: color 0.15s, background 0.15s;
}
.switch-btn.active {
  background: #ffffff;
  color: #6d28d9;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(76, 29, 149, 0.08);
}
.form-title {
  margin: 0 0 6px;
  font-size: 20px;
  font-weight: 600;
  color: #241c3d;
}
.form-tip {
  margin: 0 0 20px;
  font-size: 12px;
  color: #8b8399;
  line-height: 1.6;
}
.form-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.field-label {
  font-size: 12px;
  color: #5d5673;
}
.field-optional {
  color: #a49db8;
}
.field-input {
  height: 38px;
  border: 1px solid #ddd6ee;
  border-radius: 8px;
  padding: 0 12px;
  font-size: 13px;
  color: #241c3d;
  background: #fbfaff;
  outline: none;
  transition: border-color 0.15s, background 0.15s;
}
.field-input:focus {
  border-color: #7c3aed;
  background: #ffffff;
}
.field-input::placeholder {
  color: #b0aac2;
}
.msg {
  font-size: 12px;
  border-radius: 7px;
  padding: 8px 10px;
  line-height: 1.5;
}
.msg-error {
  background: #fdeef1;
  color: #b4235a;
  border: 1px solid #f6cede;
}
.msg-success {
  background: #eefaf3;
  color: #15734b;
  border: 1px solid #cdeedd;
}
.submit-btn {
  height: 40px;
  margin-top: 4px;
  border: none;
  border-radius: 9px;
  background: #6d28d9;
  color: #ffffff;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
  transition: background 0.15s;
}
.submit-btn:hover:not(:disabled) {
  background: #5b21b6;
}
.submit-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.form-foot {
  margin: 18px 0 0;
  text-align: center;
  font-size: 12px;
  color: #8b8399;
}
.link-btn {
  border: none;
  background: none;
  color: #6d28d9;
  font-size: 12px;
  cursor: pointer;
  padding: 0;
}
.link-btn:hover {
  text-decoration: underline;
}

@media (max-width: 900px) {
  .brand-side {
    display: none;
  }
}
</style>
