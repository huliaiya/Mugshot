// Mugshot 插件配置：通过框架的 makeConfig 落盘到 config/mugshot.yaml
// 依据：lib/plugins/config.js（makeConfig(name, default, keep, opts)）
import makeConfig from "../../../lib/plugins/config.js"

export const PLUGIN_NAME = "mugshot"
export const GITHUB_REPO_DEFAULT = "huliaiya/Mugshot"

const DEFAULT = {
  // 指令别名：默认 群主（即 #群主查看）。改成 huli 后所有业务指令变为 #huli查看；
  // 帮助指令固定为 #群主帮助，不随别名变化。可在锅巴面板修改，保存后立即生效。
  alias: "群主",
  // mugshot-server 地址（含端口），例如 http://192.168.1.10:8080 或 https://mugshot.example.com
  server_url: "http://127.0.0.1:8080",
  // 统一 Token：服务端 config.json 中的 token，App 与插件共用同一个
  token: "",
  // 兼容旧配置的令牌键名（服务端旧版本 config.json 里的 plugin_token）
  plugin_token: "",
  // fresh 查询等待设备按需上报的超时（毫秒），与服务端 fresh_timeout_ms 保持一致或略大
  fresh_timeout_ms: 8000,
  // 同一用户触发 fresh 查询的最小间隔（毫秒），冷却期内自动降级为缓存查询
  fresh_cooldown_ms: 10000,
  // 详情指令是否默认触发按需上报
  detail_fresh: true,
  // 插件更新时若插件目录的 git 没有 origin，则回退到此仓库拉取 main 分支
  github_repo: GITHUB_REPO_DEFAULT,
  // GitHub 加速镜像前缀（直连不稳时填写，如 https://ghfast.top/ 或 https://gh-proxy.com/），
  // 插件更新会优先经镜像拉取，未填写时也会自动尝试常见镜像
  github_mirror: "",
  // 启动时与每日定时检查更新（仅日志提示，不自动更新）
  auto_update_check: true,
  // 设备选择按钮每行个数（每行最多 10，总行数最多 5）
  device_btn_per_row: 5,
  // 卡片随机背景图开关；关闭后固定使用随机深色渐变底
  random_backdrop_image: true,
  // 随机背景图接口地址（留空用默认 https://t.alcy.cc/mp）
  backdrop_api: "",
}

const { config, configSave } = await makeConfig(PLUGIN_NAME, DEFAULT, {}, { watch: true })

export { config, configSave }
