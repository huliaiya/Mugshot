// 渲染背景：对齐 huli-plugins 的"随机背景图 + 半透明毛玻璃卡片"风格。
//  - 默认走远程随机图接口（与 huli-plugins 同源 https://t.alcy.cc/mp），
//    在 Node 侧拉取后内嵌为 data URI：渲染时零外网依赖，也不受协议端防盗链影响
//  - 5 分钟内存缓存并自动换图：同一时段的多张卡片共用同一背景，风格统一
//  - 获取失败回退为随机渐变深色底（纯 CSS，无外网），面板半透明毛玻璃由模板实现
//  - 失败后 40 秒短退避重试，不必等满 5 分钟才有背景图
//  - 可在配置中关闭随机背景图（random_backdrop_image）或更换图源（backdrop_api）
//  - getBackdrop 保持同步：插件加载即后台预取，指令到达时缓存通常已就绪
import { config } from "./config.js"

const BG_API = "https://t.alcy.cc/mp"
const CACHE_TTL = 5 * 60 * 1000
const RETRY_AFTER_ERROR = 40 * 1000 // 失败后短退避重试，避免一直用渐变底
const FETCH_TIMEOUT = 8000
// data URI 会内嵌进每张卡片的 HTML，过大的原图会拖慢截图；超过上限直接弃用
const MAX_INLINE_BYTES = 4 * 1024 * 1024

const PALETTES = [
  ["#0f2027", "#203a43", "#2c5364"], // 深蓝青
  ["#1a2a3a", "#2c3e50", "#4ca1af"], // 蓝
  ["#232526", "#414345", "#4b5e75"], // 石墨
  ["#0b1b33", "#173a5e", "#2f6f9f"], // 夜海蓝
  ["#141e30", "#243b55", "#2c7a78"], // 墨青
  ["#10233d", "#1f4a78", "#3d8fd6"], // 晴蓝
  ["#0d1b2a", "#1b263b", "#415a77"], // 深海
  ["#16222a", "#3a6073", "#415a77"], // 灰蓝
]

/* global logger */

let cache = null // { dataUri, ts }
let refreshing = false
let refreshTimer = null
let stopped = false

function randomGradient() {
  const p = PALETTES[Math.floor(Math.random() * PALETTES.length)]
  const angle = 115 + Math.floor(Math.random() * 50) // 115~165 度随机
  return {
    gradient: `linear-gradient(${angle}deg, ${p[0]} 0%, ${p[1]} 55%, ${p[2]} 100%)`,
    fallbackColor: p[0],
  }
}

// 彩色文字色板：固定在蓝色系（不使用紫色），每次渲染随机一个基准色相并小范围旋转出
// 6 个高亮度强调色，模板用它给标题（渐变字）、标签、数值着色——每张卡片配色略有差异，
// 但始终是浅蓝/青蓝。
// hsl 空格语法不含 & < > " '，可安全通过 art-template 的 $escape 输出。
function randomAccents() {
  const hue = 200 + Math.floor(Math.random() * 21) // 200~220：蓝 ~ 青蓝
  const offsets = [0, -16, 12, -28, 26, -8]
  // 老式逗号语法：`hsl(210 88% 70%)` 空格语法在旧 Chromium 上整条非法，文字会退成白色
  return offsets.map(o => `hsl(${(hue + o + 360) % 360}, 88%, 70%)`)
}

/** 按文件头判断真实图片格式：t.alcy.cc 返回的是 webp，不能只信 Content-Type */
function sniffMime(buf) {
  if (buf.length >= 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return "image/jpeg"
  if (buf.length >= 8 && buf.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) return "image/png"
  if (buf.length >= 12 && buf.toString("ascii", 0, 4) === "RIFF" && buf.toString("ascii", 8, 12) === "WEBP") return "image/webp"
  if (buf.length >= 6) {
    const head = buf.toString("ascii", 0, 6)
    if (head === "GIF87a" || head === "GIF89a") return "image/gif"
  }
  return ""
}

function resolveMime(buf, ctype) {
  const sniffed = sniffMime(buf)
  if (sniffed) return sniffed
  const header = String(ctype || "").toLowerCase()
  if (/^image\/(jpeg|png|webp|gif)$/.test(header)) return header === "image/jpg" ? "image/jpeg" : header
  return ""
}

async function fetchBackdropImage() {
  const api = String(config.backdrop_api || "").trim() || BG_API
  try {
    new URL(api)
  } catch {
    throw new Error(`backdrop_api 地址不合法：${api}`)
  }
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), FETCH_TIMEOUT)
  try {
    const resp = await fetch(api, {
      signal: ctrl.signal,
      redirect: "follow",
      headers: { Accept: "image/*,*/*;q=0.8" },
    })
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`)
    const ctype = (resp.headers.get("content-type") || "").split(";")[0].trim()
    const buf = Buffer.from(await resp.arrayBuffer())
    if (buf.length < 1024) throw new Error("图片内容过小")
    const mime = resolveMime(buf, ctype)
    if (!mime) throw new Error(`响应不是图片（${ctype || "未知类型"}）`)
    if (buf.length > MAX_INLINE_BYTES) {
      throw new Error(`图片过大（${(buf.length / 1024 / 1024).toFixed(1)}MB），已跳过内嵌`)
    }
    // 用无引号 url()：art-template 会 $escape 输出，双引号会被转义成 &quot; 破坏 CSS；
    // base64 字符集（A-Za-z0-9+/=）不含可转义字符，无引号形式可原样通过
    return `url(data:${mime};base64,${buf.toString("base64")}) center / cover no-repeat`
  } finally {
    clearTimeout(timer)
  }
}

function scheduleNext(delay) {
  if (stopped || refreshTimer) return
  refreshTimer = setTimeout(() => {
    refreshTimer = null
    refreshCache()
  }, delay)
  if (typeof refreshTimer.unref === "function") refreshTimer.unref()
}

function refreshCache() {
  if (stopped || refreshing) return
  if (config.random_backdrop_image === false) return
  refreshing = true
  fetchBackdropImage()
    .then(dataUri => {
      cache = { dataUri, ts: Date.now() }
      logger.info("[Mugshot] 随机背景图已更新（5 分钟后自动更换）")
      scheduleNext(CACHE_TTL)
    })
    .catch(err => {
      logger.warn(`[Mugshot] 随机背景图获取失败（${err?.message || err}），暂用渐变底色，${RETRY_AFTER_ERROR / 1000} 秒后重试`)
      scheduleNext(RETRY_AFTER_ERROR)
    })
    .finally(() => {
      refreshing = false
    })
}

/** 停止后台定时取图：插件热重载/卸载时调用，避免旧模块定时器泄漏 */
export function stopBackdrop() {
  stopped = true
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
}

/** 配置变更后立即按新配置重新预取（锅巴面板保存 background 相关字段时调用） */
export function restartBackdrop() {
  stopped = false
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
  refreshCache()
}

refreshCache()

// 返回背景与彩色文字色板，供模板 {{ backdrop.background }} / {{ backdrop.accents[i] }} 使用；
// 背景图未就绪时仅返回渐变底色；色板每次渲染随机
export function getBackdrop() {
  const { gradient, fallbackColor } = randomGradient()
  const accents = randomAccents()
  if (cache && config.random_backdrop_image !== false) {
    return { background: `${cache.dataUri}, ${gradient}`, fallbackColor, accents }
  }
  return { background: gradient, fallbackColor, accents }
}