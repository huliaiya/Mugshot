# Mugshot（AstrBot 插件）

远程查看 Android 设备当前使用状态的 AstrBot 插件：正在使用什么 App、屏幕是否亮着、电量、电池温度、充电状态、网络类型、后台应用（含小窗/悬浮窗），以及最近 24 小时各应用使用时长，可选展示 HryFine 蓝牙手表数据。

- 指令回复渲染为图片卡片（走 AstrBot 文转图服务，渲染失败自动降级为纯文本）
- 注册 11 个工具，供大模型在会话中直接调用（含一个能让模型自己出图发图的渲染工具）
- 通过 [mugshot-server](https://github.com/huliaiya/Mugshot) 获取数据；本插件不含服务端与 Android 端

要求 AstrBot `>= 4.30.0`（工具接口按该版本编写，不兼容更早版本）。

## 安装

本分支（`atae`）是 CI 从源码仓库 `plugins/astrbot_plugin_mugshot/` 自动发布的只读快照，根目录即插件目录。克隆到 AstrBot 的插件目录即可：

```bash
cd <AstrBot 目录>/data/plugins
git clone -b atae https://github.com/huliaiya/Mugshot.git astrbot_plugin_mugshot
```

国内网络可加镜像前缀：

```bash
git clone -b atae https://ghfast.top/https://github.com/huliaiya/Mugshot.git astrbot_plugin_mugshot
```

然后在 AstrBot WebUI「插件」页启用插件。若提示缺少依赖，按插件页提示安装 `aiohttp` / `Pillow`（见 `requirements.txt`）。

## 配置

在 AstrBot WebUI「插件」页打开 Mugshot 的「插件配置」：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `server_url` | `http://127.0.0.1:8080` | mugshot-server 地址 |
| `token` | 空 | 统一 Token，须与服务端、App 一致；服务端与 AstrBot 同机时留空会自动读取 |
| `command_alias` | 空 | 云崽风格别名指令前缀，填写后可用 `#<别名><动作>`；多个别名用逗号或空格分隔 |
| `fresh_timeout_ms` | `8000` | 实时刷新等待设备上报的超时（毫秒） |
| `fresh_cooldown_ms` | `10000` | 同一用户触发实时刷新的冷却（毫秒） |
| `detail_fresh` | `false` | 「详情」是否也触发实时上报（默认读缓存快照） |
| `device_btn_per_row` | `5` | 设备按钮每行个数 |
| `random_backdrop_image` | `true` | 卡片使用随机背景图 |
| `auto_update_check` | `true` | 插件加载后自动检查一次更新 |
| `github_repo` | `huliaiya/Mugshot` | 插件所在仓库 |
| `update_branch` | `atae` | 插件发布分支 |
| `github_mirror` | 空 | GitHub 加速地址（完整克隆地址或前缀） |
| `allow_git_update` | `false` | 是否允许「更新」指令直接 git 拉取 |

## 指令

指令组 `/mugshot`：

| 指令 | 说明 |
| --- | --- |
| `/mugshot 列表` | 所有已接入设备（紧凑列表，在线状态 / 最后上报），附设备按钮 |
| `/mugshot 在干嘛` | 全部设备此刻在干嘛：并发触发实时上报后渲染 |
| `/mugshot 查看 [设备名]` | 带设备名看单台实时状态；不带设备名看全部设备快照 |
| `/mugshot 详情 [设备名]` | 设备完整字段与最近上报记录 |
| `/mugshot 用过什么` | 最近 24 小时各设备用过的软件及时长 |
| `/mugshot 状态` | 服务端健康状态、版本、插件提交与可用更新 |
| `/mugshot 更新` | 检查插件更新（仅管理员） |
| `/mugshot 更新日志` | 插件最近提交记录 |
| `/mugshot 帮助` | 指令帮助卡片 |

按钮回调在 QQ 官方、Telegram、飞书、钉钉、Discord、Slack 等平台可用，其他平台降级为文字提示。卡片中的服务端地址已做脱敏。

### 别名指令（云崽风格）

在插件配置 `command_alias` 填入前缀（例如 `群主`）后，可以直接用 `#<别名><动作> [设备名]`，与 `/mugshot <动作>` 完全等价：

```
#群主列表
#群主在干嘛
#群主查看 我的手机
#群主详情
#群主用过什么
#群主状态
#群主更新日志
#群主帮助
```

多个别名用逗号或空格分隔。`#群主更新` 需要管理员权限。别名指令不受 AstrBot 唤醒前缀约束，未配置别名或前缀不匹配时不会被本插件处理。

### 渲染速度

AstrBot 的 `html_render` 走**远程**文转图服务（默认 `https://t2i.soulter.top/text2img`，可在 AstrBot 配置的 `t2i_endpoint` 里改成自建端点），每次渲染都要把整份 HTML 上传到远端、由远端截图后取回图片，因此比云崽插件的本地 puppeteer 渲染慢，这是平台差异，插件侧无法改成本地渲染。

插件已做的优化：模板里带 Shiki 运行时标记，跳过 AstrBot 默认注入的约 1.2MB 脚本，请求体积从 1MB+ 降到几十 KB。仍觉得慢时：

- 把 `random_backdrop_image` 设为 `false`：卡片改用渐变背景，不再上传内嵌背景图
- 在 AstrBot 配置里把 `t2i_endpoint` 指向自建 / 就近的文转图服务
- 渲染日志会打印每张卡片的耗时（`[Mugshot] 渲染 <模板> 用时 X s`），可用于判断瓶颈在网络还是远端渲染

## 大模型工具

由模型在会话中自动选择调用，无需指令：

| 工具 | 作用 | 参数 |
| --- | --- | --- |
| `mugshot_list_devices` | 列出所有设备及在线状态、最后上报、24 小时使用时长 | 无 |
| `mugshot_device_status` | 查询指定设备的实时状态 | `device`（必填）、`fresh` |
| `mugshot_usage_stats` | 各设备最近 24 小时的应用使用统计 | 无 |
| `mugshot_server_health` | 服务端版本、运行时长与在线设备数 | 无 |
| `mugshot_measure_heart_rate` | 下发心率测量，等待测完自动上报 | `device`（必填） |
| `mugshot_measure_blood_pressure` | 下发血压测量，等待测完自动上报 | `device`（必填） |
| `mugshot_measure_spo2` | 下发血氧测量，等待测完自动上报 | `device`（必填） |
| `mugshot_refresh_device` | 唤醒指定设备立即上报一次最新状态 | `device`（必填） |
| `mugshot_refresh_all` | 唤醒所有在线设备立即上报，返回刷新概览 | 无 |
| `mugshot_device_history` | 查询指定设备最近上报记录（时间 / 应用 / 屏幕 / 电量） | `device`（必填） |
| `mugshot_send_card` | 用与指令相同的模板渲染图片卡片，并直接发到当前会话（设备列表 / 全部状态 / 单台状态 / 24h 使用） | `view`（必填）、`device`、`fresh` |

例如直接对模型说「让我的手机连接的手表测一下心率」。需要同时升级服务端和 Android App，并保持设备在线、手表已连接；同一设备一次只能测一项。测量失败或超时会明确返回失败，历史缓存不会作为本次读数。

## 更新

- `/mugshot 更新`：默认只检查并提示到 WebUI 更新；`allow_git_update` 开启后直接 `git fetch` + `git reset --hard` 到 `atae` 分支最新快照，需在 WebUI 重载插件生效。
- 也可以手动更新：`cd data/plugins/astrbot_plugin_mugshot && git pull`，或在 WebUI「插件」页更新。

注意：本分支每次发布都会被强制覆盖（历史被重写），请勿在本分支上提交改动；`git pull` 遇到冲突时可直接 `git fetch && git reset --hard origin/atae`。

## 目录结构

```
main.py              指令组、按钮回调、渲染与发送
metadata.yaml        插件元信息
_conf_schema.json    插件配置项
requirements.txt     依赖（aiohttp、Pillow）
model/config.py      配置读写
model/server.py      服务端 HTTP / WebSocket 客户端
model/format.py      上报数据 -> 模板字段
model/backdrop.py    卡片随机背景
model/tools.py       大模型工具
model/updater.py     更新检查与更新日志
resources/html/      8 个卡片模板
```

## 来源与许可

本插件是 [Mugshot](https://github.com/huliaiya/Mugshot) 项目的 AstrBot 版本，原作者 `huliaiya`，与云崽（TRSS-Yunzai）插件 `plugins/mugshot/` 同源，共用同一套服务端接口与卡片模板。

项目采用 **GNU GPL v3.0 或更新版本**（`GPL-3.0-or-later`），并依据 GPLv3 第 7(b) 条附加署名条款，完整文本见源码仓库的 `LICENSE` 与 `NOTICE`。二次开发与分发需保留原作者署名与仓库地址。
