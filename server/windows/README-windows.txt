Mugshot 服务端 - Windows 10 及以上（64 位）
================================================

文件说明
  mugshot-server.exe      服务端主程序（控制台程序）
  mugshot-gui.exe         图形管理面板（仅 amd64 包提供）
  start-server.bat        启动服务端
  start-gui.bat           启动图形面板（仅 amd64 包）
  install-autostart.ps1   注册开机自启 + 放行防火墙（需管理员）
  config.json             首次运行后自动生成，含随机 Token

快速开始
  1. 双击 start-server.bat 启动服务端。
  2. 首次启动会在本目录生成 config.json，里面有 token 字段。
  3. 浏览器或命令行访问 http://127.0.0.1:8080/health 验证服务是否在跑。
  4. 把本机地址（如 http://192.168.1.10:8080）和 token 填到手机 App 与 Yunzai 插件。
  5. 需要图形面板时双击 start-gui.bat（面板的“运行日志/启停服务”为 Linux 专用，
     Windows 下请在命令行窗口或任务管理器里管理 mugshot-server.exe）。

开机自启
  右键 install-autostart.ps1 → 使用 PowerShell 以管理员身份运行，
  会注册计划任务 MugshotServer 并放行 TCP 8080。

升级
  退出服务端后，用新包里的 exe 覆盖旧文件即可，config.json 与 data 目录不受影响。

说明
  - 支持 Windows 10 / 11 及以上，64 位（amd64；arm64 包仅提供服务端）。
  - 若 8080 被占用，可修改 config.json 的 listen 字段或设置环境变量 MUGSHOT_LISTEN。
