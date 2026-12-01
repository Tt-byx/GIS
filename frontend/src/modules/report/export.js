/**
 * 结果导出模块（T-052 / FR-M5-04）
 * 依据：SPEC/01-requirements.md FR-M5-04, SPEC/03-api-contract.md §9 (API-07)
 */
import { exportExcel } from '@/api/exportApi'

/**
 * 生成符合规范的时间戳文件名：<prefix>_<yyyyMMddHHmmss>.<ext>
 * @param {string} prefix 文件名前缀
 * @param {string} ext 扩展名 ('csv' | 'xlsx' | 'geojson' | 'png')
 * @returns {string} 匹配 .*_\d{14}\.(xlsx|csv|geojson|png)$
 */
export function formatExportFilename(prefix = 'export', ext = 'csv') {
  const now = new Date()
  const pad = (n) => String(n).padStart(2, '0')
  const timestamp = `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}${pad(now.getHours())}${pad(now.getMinutes())}${pad(now.getSeconds())}`
  return `${prefix}_${timestamp}.${ext}`
}

/**
 * 构建带 UTF-8 BOM 的 CSV 文本内容（FR-M5-04 规则 5 / AC-M5-04-2）
 * 前 3 字节必须为 EF BB BF (\uFEFF)
 * @param {Array<{key: string, label: string}>} headers 表头定义
 * @param {Array<object>} rows 数据行
 * @returns {string} 带 BOM 的 CSV 字符串
 */
export function buildCsvContent(headers = [], rows = []) {
  const headerLabels = headers.map((h) => `"${String(h.label || '').replace(/"/g, '""')}"`)
  const lines = [headerLabels.join(',')]

  rows.forEach((row) => {
    const line = headers.map((h) => {
      const val = row[h.key] ?? ''
      const strVal = String(val).replace(/"/g, '""')
      return `"${strVal}"`
    })
    lines.push(line.join(','))
  })

  // 注入 UTF-8 BOM 字符（\uFEFF 在 UTF-8 编码下字节为 EF BB BF）
  return '\uFEFF' + lines.join('\r\n')
}

/**
 * 触发浏览器文件下载
 * @param {Blob|string} content Blob 或文本内容
 * @param {string} filename 文件名
 */
export function triggerDownload(content, filename) {
  let blob = content
  if (typeof content === 'string') {
    blob = new Blob([content], { type: 'text/csv;charset=utf-8;' })
  }

  if (
    typeof window !== 'undefined' &&
    window.URL &&
    typeof window.URL.createObjectURL === 'function' &&
    window.document
  ) {
    const url = window.URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = filename
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    window.URL.revokeObjectURL(url)
  }
}

/**
 * 从 Content-Disposition 解析后端给出的文件名（优先 RFC 5987 的 filename*）
 * 后端文件名已带时间戳，前端 MUST NOT 再叠加一次。
 * @param {string} [disposition]
 * @returns {string|null}
 */
export function parseFilenameFromDisposition(disposition) {
  if (!disposition) return null

  const star = /filename\*=\s*(?:UTF-8'')?([^;]+)/i.exec(disposition)
  if (star && star[1]) {
    try {
      return decodeURIComponent(star[1].trim().replace(/^"|"$/g, ''))
    } catch {
      // 解码失败则回落到普通 filename
    }
  }

  const plain = /filename=\s*"?([^";]+)"?/i.exec(disposition)
  return plain && plain[1] ? plain[1].trim() : null
}

/**
 * 按导出类型补齐后端必填的 params（API-07 契约 §9）
 * - STAT_DISTRICT：level 必填（district/street），缺省按 district
 * - COVERAGE：categoryL2 / thresholdMin / dataDate 均可选
 * - ANALYSIS：taskId 必填
 * @param {'STAT_DISTRICT'|'COVERAGE'|'ANALYSIS'} type
 * @param {object} params 调用方传入的筛选条件
 * @returns {object}
 */
export function buildExportParams(type, params = {}) {
  const result = { ...params }
  if (type === 'STAT_DISTRICT' && !result.level) {
    // level 缺失会被后端判 1001，这里给契约默认值，避免空结果掉到后端分支时报错
    result.level = 'district'
  }
  return result
}

/**
 * 执行结果导出
 * @param {object} param
 * @param {'STAT_DISTRICT'|'COVERAGE'|'ANALYSIS'} param.type
 * @param {'xlsx'|'csv'} [param.format='csv']
 * @param {Array<object>} [param.headers] 前端导出的表头
 * @param {Array<object>} [param.rows] 当前界面过滤/排序后的数据行
 * @param {object} [param.params] 后端导出所需的筛选条件（与界面当前筛选一致）
 * @param {string} [param.filename='export']
 * @returns {Promise<{ filename: string, rowCount: number, content?: string }>}
 */
export async function runExport({
  type = 'STAT_DISTRICT',
  format = 'csv',
  headers = [],
  rows = [],
  params = {},
  filename = 'export',
} = {}) {
  // 前端直出 CSV：只要给了表头就走，空结果也输出「只有表头」的文件
  if (format === 'csv' && headers.length > 0) {
    const csvContent = buildCsvContent(headers, rows)
    const name = formatExportFilename(filename, format)
    triggerDownload(csvContent, name)
    return {
      filename: name,
      rowCount: rows.length,
      content: csvContent,
    }
  }

  // 调用后端 API-07 导出
  const response = await exportExcel({
    type,
    format,
    params: buildExportParams(type, params),
    filename,
  })

  const blob = response.data || response
  const responseHeaders = response.headers || {}
  const disposition = responseHeaders['content-disposition'] || responseHeaders['Content-Disposition']
  // 后端文件名已含时间戳，优先采用，避免前端再叠一段
  const name = parseFilenameFromDisposition(disposition) || formatExportFilename(filename, format)
  triggerDownload(blob, name)

  const serverRowCount = Number(responseHeaders['x-row-count'] ?? responseHeaders['X-Row-Count'])
  return {
    filename: name,
    rowCount: Number.isFinite(serverRowCount) ? serverRowCount : rows.length,
  }
}
