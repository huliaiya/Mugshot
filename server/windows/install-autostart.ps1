# 以管理员身份运行：注册开机自启的计划任务，并放行 TCP 8080 防火墙
$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$exe = Join-Path $dir "mugshot-server.exe"
if (-not (Test-Path $exe)) { throw "找不到 $exe" }

$action = New-ScheduledTaskAction -Execute $exe -WorkingDirectory $dir
$trigger = New-ScheduledTaskTrigger -AtStartup
$settings = New-ScheduledTaskSettingsSet -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero)
Register-ScheduledTask -TaskName "MugshotServer" -Action $action -Trigger $trigger -Settings $settings -RunLevel Highest -Description "Mugshot 服务端" -Force | Out-Null

if (-not (Get-NetFirewallRule -DisplayName "Mugshot Server" -ErrorAction SilentlyContinue)) {
    New-NetFirewallRule -DisplayName "Mugshot Server" -Direction Inbound -Protocol TCP -LocalPort 8080 -Action Allow | Out-Null
}

Start-ScheduledTask -TaskName "MugshotServer"
Write-Host "已注册开机自启任务 MugshotServer，已放行 TCP 8080，并已启动服务端。"
Write-Host "配置与数据目录：$dir"
