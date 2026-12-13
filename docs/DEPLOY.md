# Mugshot 部署指南

Mugshot 由三部分组成：

| 组件 | 位置 | 说明 |
|------|------|------|
| mugshot-server | `server/` | Go 服务端，运行在 Ubuntu 22.04/24.04/26.04 或 Debian 13 服务器（ARM64 与 x86_64 均有预编译包） |
| Mugshot 插件 | `plugins/mugshot/` | TRSS-Yunzai ESM 插件，与 Yunzai 同机部署 |
| Mugshot App | `android/` | Android 上报端，安装在你的手机上 |

数据流：手机 App --(WebSocket / HTTP)--> mugshot-server <--(WebSocket / HTTP)-- Yunzai 插件。

## Web 管理面板（Mugshot UI，默认停用）

服务端内置了一个单文件 Web 管理面板，但**默认不对外提供**：管理只走「Mugshot 管理」App 与服务器桌面上的「Mugshot 服务端」图形界面，浏览器入口不再暴露。

需要时可在 `config.json` 写 `"webui_enabled": true`（或设环境变量 `MUGSHOT_WEBUI=1`）后重启服务，再：

- **本机**：打开 `http://127.0.0.1:8080/ui/`（或根路径 `/`，会自动跳转到 `/ui/`），同机会话自动免授权读取 Token 并直连
- **远程**：在任意设备的浏览器打开 `http://<服务器地址>:8080/ui/`，在连接页填入服务器地址与 `config.json` 里的 Token 即可
- **独立客户端**：把面板 HTML 存到本地双击打开（`file://`），填服务器地址 + Token，也能远程连服务器改配置——服务端已开放 CORS，令牌由你显式填入、不走 Cookie，不存在 CSRF 风险

面板功能：

- **设备**：在线/离线状态、电量、心率、步数、当前前台应用、最近上报时间，支持 5 秒自动刷新
- **配置**：远程查看/修改监听地址、Token（可一键生成新 Token）、上报频率、数据保留天数、离线判定、下载镜像、自动检查更新；保存即时生效，改端口无需重启进程
- **关于**：版本、提交、运行时长、设备总数/在线数、最新版本检查

右上角 🌓 可切换亮色/暗色主题，整套界面为毛玻璃（glassmorphism）风格。

## 1. 部署 mugshot-server（Ubuntu / Debian 13，ARM64 / x86_64）

### 1.1 方式一：.deb 包一键安装（推荐，ARM64 与 x86_64）

从 GitHub Release 下载对应架构的 .deb，然后：

```bash
# Ubuntu：mugshot-server_<构建哈希>_arm64.deb
sudo apt install ./mugshot-server_<构建哈希>_arm64.deb
# Debian 13：文件名带 _debian13 后缀（trixie 原生编译的桌面端 GUI + 服务端）
sudo apt install ./mugshot-server_<构建哈希>_arm64_debian13.deb
# 或: sudo dpkg -i mugshot-server_<构建哈希>_arm64.deb
# 构建哈希 = Release 对应提交的 Git 短哈希，见 Release 页资产名
```

注意：mugshot-server 是后台服务，由 systemd 自动启动并开机自启；桌面操作通过图形管理面板完成。

包会自动完成：

- 安装服务端 `/usr/bin/mugshot-server`、图形面板 `mugshot-gui`、终端工具 `mugshot-ctl`
- 应用菜单只注册一个入口：
  - **"Mugshot 服务端"**（图形界面）：四个页签——概览（运行状态 / 在线设备列表，每台设备可「移除」或「删除」：移除只从列表隐藏、历史保留，设备下次上报会自动回来；删除会连同历史数据一起清除，均需二次确认；被移除的设备可在同一列表中「恢复」）、运行日志（默认"只看本次运行"，可一键切换"最近 24 小时"完整历史；重启只影响显示范围，日志文件/journal 原样保留，切到该页自动加载最新，最多显示最近 500 行，无需另开窗口）、接入信息（地址与 Token 查看复制 / 检查更新与一键更新）、设置（监听地址、Token、上报上限、数据保留天数、离线判定、下载镜像、自动检查更新；支持保存设置与一键生成新 Token）。设置全部即时生效，改监听端口不用重启服务：服务端直接换到新端口，"接入信息"页里的地址自动同步成新端口（主机名保持不变），App 与插件按新地址连接即可。GUI 与服务端同机时自动免授权读取服务端 Token 并显示出来，可直接复制给 App 和插件，不需要输入密码或授权弹窗；查看日志如遇权限提示，可 `sudo usermod -aG systemd-journal $USER` 后重新登录，一劳永逸
  - 关闭窗口时图形面板会收进系统托盘继续在后台运行（状态与设备列表照常刷新），从托盘图标菜单可"显示主窗口"重新打开或"退出"彻底结束进程；无桌面会话（如纯 SSH）不启用托盘，关闭窗口即退出
  - `mugshot-ctl` 终端菜单保留在系统里（无菜单图标），无桌面环境或 SSH 场景在终端直接运行
- 注册 systemd 服务 `mugshot-server`（`Restart=always`，`RestartSec=5`）并立即启动
- 创建 `mugshot` 系统用户与数据目录 `/var/lib/mugshot`
- 生成配置 `/etc/mugshot/config.json`（首次启动自动生成随机 token 并写回，App、插件与 GUI 共用同一个 Token）

安装完成后获取手机 App 与插件需要的 Token（App、插件、GUI 共用同一个）：

```bash
sudo cat /etc/mugshot/config.json        # 直接查看 token 字段
# 或打开应用菜单"Mugshot 服务端"，在"接入信息"页或"设置"页直接复制 Token
curl http://127.0.0.1:8080/health        # 验证服务在跑
```

> 旧版本配置文件里的 `device_token` / `plugin_token` 仍然可用，服务端启动时会自动迁移为统一的 `token` 字段（优先取 plugin_token，其次 device_token），无需手工修改。

> v1.0.19 起，服务端轮换 Token 后旧 Token 立即失效（含配置文件里的兼容字段），GUI 与插件收到 401 时会自动从本机服务端（`/local/config`，仅回环可达）同步新 Token 并重试一次，无需手工复制。指向远程服务端时自动同步不可用，请在"接入信息"页复制 Token 手动填写。

> 设置页保存后全部即时生效，无需重启服务：监听地址会直接切换到新端口（端口被占用时保留原端口并给出提示），上报上限、数据保留天数、离线判定、下载镜像、自动检查更新等立即按新值执行。改端口后 App 与插件需要改用新地址连接。

升级：下载新 .deb 再次 `apt install ./...` 即可，配置与数据自动保留。彻底卸载：`sudo apt purge mugshot-server`（配置/数据需按提示手动删除）。

> v1.0.18 修复了 GUI"设置"页保存提示 HTTP 500 的问题（systemd 单元未放行 `/etc/mugshot`，且目录归属不是服务用户）。升级后 postinst 会自动修正权限并重启服务；如仍失败，执行 `sudo systemctl daemon-reload && sudo systemctl restart mugshot-server`。

### 1.2 方式二：install.sh 脚本安装

按架构下载 tar 包（x86_64 用 `mugshot-server_linux_amd64_<版本>.tar.gz`，ARM64 用 `..._arm64_...`）并解压，然后：

```bash
sudo ./install.sh
```

脚本会：创建 `mugshot` 系统用户、安装到 `/opt/mugshot`、生成 `config.json`（含自动生成的 token，App 与插件共用同一个）、安装 `mugshot-ctl` 到 `/usr/local/bin`、注册并启动 systemd 服务。

### 1.3 方式三：Docker / NAS（amd64 / arm64 / armv7）

每次推送 master 都会自动构建并推送多架构镜像，无需本地编译：

| 平台 | 适用设备 |
| --- | --- |
| `linux/amd64` | x86_64 服务器、群晖/威联通等 x86 NAS |
| `linux/arm64` | ARM64 服务器、树莓派 4/5、ARM64 NAS |
| `linux/arm/v7` | 32 位 ARM NAS（如群晖 DS218play） |

```bash
# 直接运行，配置与数据都落在当前目录的 data/
docker run -d --name mugshot-server --restart unless-stopped \
  -p 8080:8080 -v "$PWD/data:/data" \
  ghcr.io/huliaiya/mugshot:dev
```

或用仓库内的 compose 文件（群晖 Container Manager：项目 → 新增 → 选择 `server/docker-compose.yml`）：

```bash
cd server && docker compose up -d
```

- 首次启动自动生成 `config.json` 与随机 Token：`docker exec mugshot-server cat /data/config.json`
- 注意：Docker 网桥下 GUI/插件的 `/local/config` 自动同步不可用（来源是网关 IP 而非回环），请手动复制上面的 Token 填写
- 验证：`curl http://127.0.0.1:8080/health`
- 升级：`docker compose pull && docker compose up -d`，`./data` 中的配置与历史数据保留；容器内不要用 `--update`，更新镜像即更新服务端
- 镜像标签：`dev` 跟随 master 最新构建；打 `v*` tag 时另推 `latest`、`<版本>`、`<主>.<次>`

### 1.5 方式五：Windows 10 及以上（64 位）

每次构建会产出两个 zip，dev 预发布里另有固定名 `mugshot-windows-amd64-dev.zip` / `mugshot-windows-arm64-dev.zip`：

| 包 | 内容 | 适用 |
| --- | --- | --- |
| `mugshot-windows-amd64_<构建哈希>.zip` | `mugshot-server.exe` + `mugshot-gui.exe` + 启动脚本 | Windows 10/11 x64 |
| `mugshot-windows-arm64_<构建哈希>.zip` | `mugshot-server.exe` + 启动脚本 | Windows 10/11 on ARM（GUI 暂未提供 arm64） |

使用步骤：

1. 解压后双击 `start-server.bat` 启动服务端，首次运行在本目录生成 `config.json` 与随机 Token
2. 打开 `config.json` 复制 `token`；`curl http://127.0.0.1:8080/health` 验证服务
3. 需要图形面板时双击 `start-gui.bat`（"运行日志/启停服务"为 Linux 专用，Windows 下请直接管理 `mugshot-server.exe`）
4. 开机自启：右键 `install-autostart.ps1` → 以管理员身份运行，会注册计划任务 `MugshotServer` 并放行 TCP 8080
5. App 与插件填 Windows 机器的局域网地址（如 `http://192.168.1.10:8080`）和同一个 Token

> Windows 包均为 64 位；升级时退出服务端后用新包覆盖 exe 即可，`config.json` 与 `data` 目录保留。

### 1.6 方式六：手动部署

```bash
sudo useradd -r -s /usr/sbin/nologin mugshot
sudo mkdir -p /opt/mugshot/data
sudo cp mugshot-server /opt/mugshot/
sudo cp mugshot-server.service /etc/systemd/system/
```

生成配置 `/opt/mugshot/config.json`：

```json
{
  "listen": "0.0.0.0:8080",
  "token": "换成长随机串",
  "data_dir": "/opt/mugshot/data",
  "retention_days": 7,
  "github_repo": "你的GitHub用户名/Mugshot",
  "github_mirror": ""
}
```

> 令牌生成：`openssl rand -hex 24`。App 与插件填写同一个 token，服务端校验 token 与 device_id 的绑定关系。

启动：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now mugshot-server
systemctl status mugshot-server
```

### 1.4 命令行管理（SSH / 无桌面服务器）

`mugshot-ctl` 不带参数时是交互式菜单；带子命令时适合脚本与 SSH 单次执行：

```bash
sudo mugshot-ctl status            # 服务状态 + /health + 在线设备数
sudo mugshot-ctl devices           # 设备列表（JSON，不唤醒手机）
sudo mugshot-ctl show 我的手机      # 单台设备最近快照详情
sudo mugshot-ctl token             # 显示统一 Token（App 与插件共用）
sudo mugshot-ctl config            # 查看完整配置
sudo mugshot-ctl set listen=:8080 token=auto
sudo mugshot-ctl restart           # 配置修改后重启生效
sudo mugshot-ctl logs 100          # 最近 100 行日志；logs -f 实时跟随
sudo mugshot-ctl start|stop        # 启动 / 停止服务
```

也可以直接用服务端二进制管理配置，不依赖 jq：

```bash
/usr/bin/mugshot-server --config /etc/mugshot/config.json --print-config
sudo /usr/bin/mugshot-server --config /etc/mugshot/config.json --set token=auto --set retention_days=14
```

> `mugshot-ctl set` 只改配置文件，不热切换端口；改完执行 `mugshot-ctl restart`。App 与插件使用同一个 Token。

### 1.5 验证

```bash
curl -s http://127.0.0.1:8080/health
curl -s -H "Authorization: Bearer <token>" http://127.0.0.1:8080/devices
```

### 1.6 systemd 说明

内置 `mugshot-server.service` 特性：

- `Restart=always` + `RestartSec=5`：崩溃/自更新退出后 5 秒自动拉起
- `Type=notify` + sd_notify 集成：就绪/看门狗心跳上报 systemd
- 看门狗（可选）：取消注释 `WatchdogSec=30`，进程每半周期自动喂狗
- 安全加固：`NoNewPrivileges` / `ProtectSystem=strict` / `PrivateTmp`（数据目录通过 `ReadWritePaths` 放行）
- 日志：`journalctl -u mugshot-server -f`（日志中 token 只显示前 4 位掩码）

> 自更新说明：`#群主更新` 触发后，服务端会从 GitHub Release（可配 `github_mirror` 前缀加速）下载新二进制替换自身，然后主动退出，由 systemd `Restart=always` 拉起新版本，约 5~10 秒恢复。

### 1.7 公网暴露与 TLS（反向代理转发 HTTPS + WebSocket）

仅在内网使用时无需 TLS。公网部署强烈建议前置 Nginx / Caddy 做 HTTPS 终结并透传 WebSocket。
两个 WS 端点（`/ws/device` 设备、`/ws/plugin` 插件）都**必须**正确转发 `Upgrade` 与 `Connection` 头，
否则 WebSocket 握手拿不到 101 响应，客户端表现为"连不上"——这是最常见的配置坑。

**Nginx 示例**（`/etc/nginx/conf.d/mugshot.conf`，证书换成你的）：

```nginx
upstream mugshot {
    server 127.0.0.1:8080;
}

server {
    listen 443 ssl;
    server_name mug.example.com;

    ssl_certificate     /etc/nginx/ssl/mug.example.com.pem;
    ssl_certificate_key /etc/nginx/ssl/mug.example.com.key;

    # 设备 WS（/ws/device）+ 插件 WS（/ws/plugin）+ HTTP API 统一透传
    location / {
        proxy_pass http://mugshot;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header Host $host;
        # 长连接保活：避免代理侧 60s 默认读超时把 WS 掐断
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;
    }

    # /local/config 仅本机回环可读，代理层一律 404 屏蔽，避免 Token 被外部经代理读取
    location = /local/config {
        return 404;
    }
}
```

**Caddy 示例**（自动 HTTPS，内置 WebSocket 透传，无需手写 Upgrade）：

```
mug.example.com {
    # 屏蔽 /local/config，避免外部经代理读到本机免授权的 Token
    handle /local/config {
        abort
    }
    handle {
        reverse_proxy 127.0.0.1:8080 {
            flush -1
        }
    }
}
```

代理配好后，App 与插件中的服务器地址填 `https://mug.example.com`（带 `https://`），
插件会自动派生出 `wss://mug.example.com/ws/plugin`、App 派生 `wss://mug.example.com/ws/device`。

> 服务端取真实 IP 的逻辑：只有当**直连 peer 是回环地址**（即代理与 Go 服务同机）时，
> 才信任 `X-Forwarded-For` 取原始客户端 IP；直连 peer 非回环时不信任该头，防止公网客户端伪造。
> 同机部署 nginx 转发时 peer 即回环，能正确还原设备/插件的真实 IP；跨机部署时日志里显示的是代理 IP。

> 注意：`/local/config` 只允许本机回环访问，用于 GUI 免授权读取 Token；前面挂了反向代理后务必在代理层屏蔽该路径（见上例），否则外部可借代理读到 Token。

## 2. 部署 Yunzai 插件

前提：TRSS-Yunzai（Miao-Yunzai/TRSS-Yunzai 均可，需支持 ESM 插件加载）、已配置 puppeteer 渲染器（图片渲染必需）。

### 2.1 方式一：克隆插件专用分支（推荐）

仓库的 `main` 分支由 CI 从 `master` 的 `plugins/mugshot` 自动生成，根目录就是插件本体，每次推送到 `master` 都会强制覆盖（只读快照，勿直接修改）：

```bash
cd <Yunzai根目录>/plugins
git clone -b main https://github.com/huliaiya/Mugshot.git mugshot
```

### 2.2 方式二：Release 包

下载 Release 中的 `mugshot-plugin_<版本>.tar.gz`，解压到 `<Yunzai根目录>/plugins/mugshot`：

```bash
mkdir -p <Yunzai根目录>/plugins/mugshot
tar -xzf mugshot-plugin_1.0.1.tar.gz -C <Yunzai根目录>/plugins/mugshot --strip-components=1
```

> 注意：此方式解压出的插件目录不是 git 仓库，`#群主更新` 无法自动更新插件（会提示改用 git 安装）；需要一键更新请用方式一。

### 2.3 方式三：完整仓库

`master` 分支包含 Android App、服务端、插件与文档的完整源码；把插件目录软链到 `plugins/mugshot` 使用：

```bash
cd <Yunzai根目录>/plugins
git clone https://github.com/huliaiya/Mugshot.git
ln -s "$(pwd)/Mugshot/plugins/mugshot" ./mugshot
```

首次运行后编辑 `<Yunzai根目录>/config/mugshot.yaml`：

```yaml
server_url: "http://服务器IP:8080"
token: "与服务端同一个 Token（GUI 接入信息页可直接复制）"
alias: "群主"                # 指令前缀，1-12 位中文/字母/数字/下划线
plugin_token: ""        # 兼容旧配置的键名，填了同样生效
fresh_timeout_ms: 8000      # 实时查询等待设备上报的超时
fresh_cooldown_ms: 10000    # 同一用户实时查询冷却
detail_fresh: true          # #群主详情 是否默认触发实时
github_repo: "你的GitHub用户名/Mugshot"
auto_update_check: true
device_btn_per_row: 5       # 设备选择按钮每行个数（最多 10）
```

重启 Yunzai 生效。日志出现 `已连接 mugshot-server WebSocket 订阅` 即成功。

> 注意：`#群主列表` 等所有回复均为图片，依赖 Yunzai 渲染器可用（`config/renderer.yaml`）。

### 修改指令别名

默认所有指令以 `#群主` 开头，可以把前缀改成更容易记的词（如 `huli`），改完后指令变为 `#huli查看`、`#huli列表` 等。

两种改法：

1. 锅巴面板：插件配置 →「指令」→「指令别名」，保存后立即生效，无需重启
2. 手动改配置：编辑 `config/mugshot.yaml` 的 `alias` 字段后重启 Yunzai

```yaml
alias: "群主"
```

规则与注意事项：

- 只允许中文、字母、数字、下划线，长度 1-12 位；开头的 `#` 会被自动去掉；留空或非法值回退 `群主`
- 查询类指令跟随别名（查看、详情、在干嘛、列表、用过什么、状态、更新日志）
- `#群主帮助` 与 `#群主更新` 固定不变：改名后仍能查看当前别名，改错别名也能更新插件恢复
- 改名后旧前缀立即失效；卡片提示与 QQBot 按钮内的指令会同步更新
- 别名与其他插件常用前缀（如 `帮助`、`管理`）冲突时容易混淆，建议使用专属词
- 仅修改别名不会影响设备名、Token、服务端地址等其它配置

## 3. 安装 Android App

1. 从 Release 下载 APK 安装（release APK 已用仓库内置签名密钥签名，包名 `com.Mugshot.huli`，可直接安装；升级版本可覆盖安装，签名一致）。安装时系统会提示"未知来源应用"，允许即可。
2. 首启阅读隐私政策并点击"同意并继续"（同意前 App 不发起任何网络请求）。
3. 底部导航切换到"设置"页，填写：
   - 服务器地址：`http://服务器IP:8080`
   - Token：服务端 GUI 的"接入信息"页或"设置"页可直接复制（与插件共用同一个）
   - 设备名称：群聊中显示的名字
4. 回到"首页"按提示完成权限引导：
   - **使用情况访问权限**（前台应用采集必需，系统特殊权限，需手动授予）
   - **通知权限**（Android 13+）
   - **电池优化白名单**（保持后台稳定）
   - **厂商自启动引导**（小米/华为/OPPO/vivo/三星等，App 会尝试直接跳转对应管理页）
5. 首页显示连接状态与实时设备信息（电池/网络/屏幕/前台应用等）；"设置"页可切换主题外观（跟随系统/浅色/深色，默认跟随系统）；"关于"页的版本号即构建时的 Git 短哈希（系统设置-应用信息中显示一致），并可检查更新（按发布版本比较）。状态显示"已连接服务器"即成功。

### Android 15 dataSync 限制

Android 15 对 `dataSync` 类型前台服务有每日约 6 小时运行配额。超时后系统会停止前台服务，此时：

- App 内的 WorkManager 会继续以 15 分钟为周期通过 HTTP（`POST /api/v1/report`）兜底上报
- 实时查询（request_report）在该时段可能降级为缓存数据
- 重新打开 App 即可重新拉起前台服务

### 连接与后台保活

- 断线自动重连：采用指数退避（1 秒起，最长 5 分钟），连接成功后自动复位
- 网络恢复即重连：App 监听网络状态，切换 Wi-Fi/移动数据或退出飞行模式后立即重连，不必等待退避计时
- 常驻通知：前台服务运行时显示常驻通知（点击可回到 App）；服务被系统回收后，回到 App、开机或应用更新后都会自动重新拉起
- 从最近任务划掉 App 后服务继续运行；Android 15 的 dataSync 配额耗尽后由 WorkManager 周期 HTTP 上报兜底
- 首页会实时显示后台服务的连接状态（在线/连接中/离线/错误），无需手动刷新

### 蓝牙手表（可选）

1. 打开 App 首页「蓝牙手表」卡片，开启开关；Android 12+ 授权「附近的设备」，Android 11- 授权定位
2. 手表保持开机并靠近手机，App 自动扫描并连接，首次连接会完成绑定与校时
3. 连接成功后卡片显示电量、步数、心率、睡眠、血氧、血压与固件版本，点「立即同步」可手动刷新
4. 手表数据随定时上报一起发送，群内 `#群主查看`、`#群主详情`、`#群主在干嘛` 会自动展示手表区块
5. 换表或连错设备时，关闭再开启开关会重新扫描；已保存的 MAC 会优先用于回连

### 应用内更新

App 启动与每日会检查 GitHub Releases（主源 api.github.com，失败自动切换备用源）。发现新版本时下载 APK 并拉起安装器，首次需要授予"安装未知应用"权限。

### 从管理端 App 更新服务端

管理端「关于」页新增两个入口：

- **更新服务端**：先查最新 Release 并展示版本说明，确认后让服务端自行下载、校验（大小 / SHA-256 / `--version` 实测）并替换二进制，随后退出由 systemd 拉起新版本，约 5~10 秒恢复。
- **服务器 sudo 密码**：仅在非 systemd 场景（手动运行、自定义部署）需要。服务端以普通用户运行、二进制目录属 root 时，填好密码后服务端会用 `sudo -S` 提权替换（密码经 stdin 传入，不进命令行、不写日志）。密码用 Android Keystore 加密存放在手机本地，只发给当前配置的服务器，可随时清除。

**标准 systemd 安装不需要密码**：服务单元带 `NoNewPrivileges=true` + `ProtectSystem=strict`，进程自身既不能 sudo、也写不进 `/usr` 或 `/opt`。因此安装时会额外装两个单元：

| 单元 | 作用 |
|------|------|
| `mugshot-update.path` | 监视数据目录下的 `update.request`，一出现就触发助手 |
| `mugshot-update.service` | 以 root 运行 `mugshot-server --apply-update <request>`：二次校验版本 → 备份旧二进制 → 同目录 `.new` + `rename` 原子替换 → `systemctl restart mugshot-server` |

服务进程只负责「下载 + 校验 + 落请求文件」，真正的替换由 root 助手完成，所以管理端点更新时不用填任何密码。请求文件一次性消费，助手失败时 `ExecStopPost` 会清掉它，管理端会看到版本未变化并给出提示。

> deb 与 `install.sh` 安装都会带这两个单元；老版本升级到本版后单元会自动安装并启用。

> 若服务端是 deb 安装（`ProtectSystem=strict` 把 `/usr` 挂成只读），即使有 sudo 也无法在服务内写 `/usr`，此时 App 会提示改用 `sudo apt install ./mugshot-server_*.deb` 升级，或改用 install.sh 装到 `/opt/mugshot`（该目录在 `ReadWritePaths` 内，可直接自更新）。

## 4. 使用（群聊/私聊发给 Bot）

| 指令 | 说明 |
|------|------|
| `#群主帮助` | 指令帮助（图片） |
| `#群主列表` | 所有设备概览 |
| `#群主查看 [设备名]` | 实时查看（默认 fresh，10 秒冷却） |
| `#群主在干嘛 [设备名]` | 同上（别名） |
| `#群主详情 [设备名]` | 完整字段 + 最近 10 条上报记录 |
| `#群主状态` | 服务端健康状态与版本 |
| `#群主更新` | 一条指令检查并直接更新服务端与插件，无需二次确认（仅 Master） |

- 多台设备时省略设备名会返回设备选择卡片（QQBot 适配器下带按钮）
- 实时查询触发 `request_report`，设备在几秒内回报 `live` 数据；超时/离线/冷却自动降级缓存并标注 `CACHE`
- 按钮仅 QQBot 适配器（如 QQBot.yaml 协议端）可用，其他协议端自动降级为纯图片

## 5. CI 产出

| Workflow | 触发 | 产物 |
|----------|------|------|
| build-android | push android/** 或 tag `v*` | 已签名 release APK（包名 `com.Mugshot.huli`） |
| build-linux | push 或 tag `v*` | Ubuntu 与 Debian 13 各一套（ARM64/x86_64）：`mugshot-server_<构建哈希>_<arch>.deb`（内含 GUI 面板，Debian 13 版本名带 `_debian13`）、`mugshot-server_linux_<arch>_<构建哈希>.tar.gz`、裸二进制（固定名，供服务端自更新）、`mugshot-gui_linux_<arch>`、`mugshot-plugin_<ver>.tar.gz` |
| docker | push 或 tag `v*` | 多架构镜像 `ghcr.io/huliaiya/mugshot:dev`（amd64/arm64/armv7，每次构建都推）；tag 构建另推 `latest`、版本号与主次版本号 |
| windows | push 或 tag `v*` | `mugshot-windows-amd64_<构建哈希>.zip`（服务端 + GUI）与 `mugshot-windows-arm64_<构建哈希>.zip`（仅服务端），Windows 10+ |

服务端软件版本号 = 构建时的 Git 短哈希（`mugshot-server --version`、`/version` 接口可见）；更新检查按发布 tag 比较，与产物名中的哈希互不影响。

- tag 构建会自动创建 GitHub Release（下载页）并附加全部产物
- 插件内容会自动同步到仓库 `main` 分支（插件根目录），供 `git clone -b main` 安装

Android 发布签名使用仓库内置的 `android/app/mugshot-release.keystore`（PKCS12，别名 `com.Mugshot.huli`，密码见 app/build.gradle.kts），CI 无需额外 Secrets；CI 会用 apksigner verify 校验签名。如需更换签名，替换该 keystore 文件并同步修改 build.gradle.kts（注意：换签名后无法覆盖安装旧版本，需先卸载）。

每次发版都要递增 `android/app/build.gradle.kts` 里的 `versionCode`：新包版本号与已安装版本相同时，系统会以「降级安装」为由拒绝覆盖安装，签名一致也无法直接升级。

打 tag 发布：`git tag v1.0.0 && git push origin v1.0.0`，三个 workflow 会自动构建并附到 Release。

## 6. 分支与二次开发

| 分支 | 内容 | 说明 |
| --- | --- | --- |
| `master` | Android App、Go 服务端、插件、文档与构建脚本的完整源码 | 开发与提交目标，Issue/PR 请提交到这里 |
| `main` | 由 CI 从 `master` 的 `plugins/mugshot` 生成的孤儿快照 | 根目录即插件，供直接克隆安装与插件自更新 |

直接修改 `main` 的内容会被下一次同步覆盖；二次开发请在 `master` 上修改插件目录。

### 许可证与署名

项目采用 GNU GPL v3.0 或更新版本（`GPL-3.0-or-later`），并依据 GPLv3 第 7(b) 条附加署名条款，详见仓库 `LICENSE` 与 `NOTICE`。

分发或二次开发时必须：

- 保留原作者版权声明、`LICENSE`、`NOTICE`
- 在 README、App/插件帮助或"关于"入口、分发包描述中保留原作者 `huliaiya` 与原始仓库 `https://github.com/huliaiya/Mugshot`
- 标注修改过的文件与日期，说明基于 Mugshot 修改
- 修改版继续以 GPL-3.0-or-later 发布，不得闭源分发

## 7. 故障排查

| 现象 | 排查 |
|------|------|
| App 一直"连接失败" | 检查 server_url 可达（`curl /health`）、App 内 Token 与服务端一致、服务器防火墙放行端口 |
| 插件日志无 WS 订阅 | `config/mugshot.yaml` 的 plugin_token 与服务端 token 不一致；或 Node < 22 且无 ws 包（`npm ls ws`） |
| 服务端日志刷「插件鉴权失败」 | 插件与服务端 Token 不一致。v1.0.19 起同机部署会自动同步新 Token；远程服务端请在"接入信息"页复制 Token 填到 `config/mugshot.yaml` 的 `token` 字段。同一 IP+路径的失败日志每分钟只记一条并汇总次数 |
| GUI 报「HTTP 401: unauthorized」 | GUI 缓存的 Token 已过期。v1.0.19 起同机部署会自动同步新 Token 并重试；远程服务端请在"接入信息"页手动填写后点"生成新 Token"或保存 |
| 查询永远显示 CACHE | 设备未在线/未授予使用情况权限/被厂商杀后台（看 App 权限面板与通知栏） |
| 切网络/飞行模式后长时间未恢复 | 新版会在网络恢复时立即重连；点首页"重新测试连接"可手动重连，仍失败则查服务器地址与设备令牌 |
| 挂反向代理后设备/插件连不上（直接连可以） | 代理未转发 WebSocket：Nginx 必须加 `proxy_http_version 1.1` + `Upgrade`/`Connection "upgrade"` 两个头（见 1.6）；Caddy 自带。另确认代理把 `Upgrade`/`Connection` 透传、读超时设长（`proxy_read_timeout 3600s`） |
| 回复无图片 | Yunzai 渲染器未配置（puppeteer），检查 `config/renderer.yaml` |
| 按钮不显示 | 仅 QQBot 适配器支持按钮，其他协议端正常降级 |
| 更新检查失败 | 插件：插件目录不是 git 仓库（改用 `git clone` 安装）或仓库无 `origin`；服务端：`github_repo` 未改成实际仓库，或服务器无法访问 GitHub（配置 `github_mirror`） |
| GUI"设置"页保存失败（HTTP 500） | 服务用户没有写 `/etc/mugshot` 的权限：先升级到 v1.0.18+（单元增加 `ReadWritePaths=/etc/mugshot`，postinst 会把目录归属改为 `mugshot`）再 `sudo systemctl restart mugshot-server`；v1.0.18 起目录不可写时自动回退为原地覆写，日志会给出具体原因（`journalctl -u mugshot-server | grep 保存设置失败`） |
| 双击"Mugshot 服务端"没有反应 | 桌面入口已改为经 `mugshot-gui-launcher` 启动：日志写到 `~/.cache/mugshot/gui.log`，首次失败会自动用软件渲染（llvmpipe）重试一次，仍失败会弹窗给出缺库的安装命令。手动排查：`cat ~/.cache/mugshot/gui.log`；缺图形库时 `sudo apt install -y libgl1 libglvnd0 libopengl0 libegl1 libx11-6 libxcursor1 libxi6 libxinerama1 libxrandr2 libxrender1 libxxf86vm1 libosmesa6`；无桌面/SSH 会话改用 `mugshot-ctl` |
