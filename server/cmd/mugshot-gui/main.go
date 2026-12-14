// mugshot-gui 是 Mugshot 服务端的桌面管理程序：
// 展示运行状态与设备列表，管理 Token、启停服务、查看最近 24 小时运行日志。
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"fyne.io/fyne/v2"
	"fyne.io/fyne/v2/app"
	"fyne.io/fyne/v2/container"
	"fyne.io/fyne/v2/dialog"
	"fyne.io/fyne/v2/driver/desktop"
	"fyne.io/fyne/v2/layout"
	"fyne.io/fyne/v2/theme"
	"fyne.io/fyne/v2/widget"
)

//go:embed icon.png
var iconPNG []byte

type healthResp struct {
	OK            bool   `json:"ok"`
	Version       string `json:"version"`
	Commit        string `json:"commit"`
	UptimeSec     int64  `json:"uptime_sec"`
	DevicesTotal  int    `json:"devices_total"`
	DevicesOnline int    `json:"devices_online"`
}

type deviceRow struct {
	DeviceID     string `json:"device_id"`
	DeviceName   string `json:"device_name"`
	Model        string `json:"model"`
	Online       bool   `json:"online"`
	LastReportAt int64  `json:"last_report_at"`
	ReportCount  int64  `json:"report_count"`
	Hidden       bool   `json:"hidden"`
	LastReport   struct {
		Payload struct {
			Watch measureWatch `json:"watch"`
		} `json:"payload"`
	} `json:"last_report"`
}

type devicesResp struct {
	OK      bool        `json:"ok"`
	Devices []deviceRow `json:"devices"`
}

type measureWatch struct {
	Connected bool   `json:"connected"`
	Name      string `json:"name"`
	HeartRate int    `json:"heart_rate"`
	Spo2      int    `json:"spo2"`
	BP        string `json:"blood_pressure"`
}

type measureResp struct {
	OK         bool   `json:"ok"`
	DataSource string `json:"data_source"`
	Error      string `json:"error"`
	Note       string `json:"note"`
	Device     struct {
		LastReport struct {
			Payload struct {
				Watch measureWatch `json:"watch"`
			} `json:"payload"`
		} `json:"last_report"`
	} `json:"device"`
	Report struct {
		Payload struct {
			Watch measureWatch `json:"watch"`
		} `json:"payload"`
	} `json:"report"`
}

type versionResp struct {
	Version string `json:"version"`
	Latest  string `json:"latest"`
	Update  bool   `json:"update"`
}

type client struct {
	base string
	hc   *http.Client
	// refresh 在服务端返回 401 时被调用：尝试从本机服务端重新取得统一 Token。
	// 服务端换过 Token 后，本地缓存的旧值会让所有鉴权请求失败，
	// 没有这条自愈路径时界面会永久卡在 401，连"生成新 Token"都点不动。
	refresh func() (string, error)

	mu  sync.Mutex
	tok string
}

func (c *client) token() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.tok
}

func (c *client) setToken(tok string) {
	c.mu.Lock()
	c.tok = tok
	c.mu.Unlock()
}

func (c *client) get(path string, needAuth bool) ([]byte, error) {
	return c.do(http.MethodGet, path, needAuth)
}

func (c *client) post(path string, needAuth bool) ([]byte, error) {
	return c.do(http.MethodPost, path, needAuth)
}

// postSlow 用于耗时较长的接口（自更新要下载并校验二进制），单独放宽超时。
func (c *client) postSlow(path string, timeout time.Duration) ([]byte, error) {
	hc := &http.Client{Timeout: timeout}
	req, err := http.NewRequest(http.MethodPost, strings.TrimRight(c.base, "/")+path, nil)
	if err != nil {
		return nil, err
	}
	if tok := c.token(); tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	out, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode == http.StatusUnauthorized && c.refresh != nil {
		if newTok, rerr := c.refresh(); newTok != "" && rerr == nil {
			c.setToken(newTok)
			return c.postSlow(path, timeout)
		}
	}
	if resp.StatusCode != http.StatusOK {
		return nil, httpError(resp.StatusCode, out)
	}
	return out, nil
}

// postJSON 发送 JSON 请求体并读取响应（鉴权同 do）。
func (c *client) postJSON(path string, body any) ([]byte, error) {
	data, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}
	return c.doWithBody(http.MethodPost, path, true, data)
}

// postMeasure 用于测量接口：单独长超时，带 JSON 请求体，等手表实测一次后返回。
func (c *client) postMeasure(path string, body any, timeout time.Duration) ([]byte, error) {
	data, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}
	hc := &http.Client{Timeout: timeout}
	req, err := http.NewRequest(http.MethodPost, strings.TrimRight(c.base, "/")+path, bytes.NewReader(data))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if tok := c.token(); tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	out, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode == http.StatusUnauthorized && c.refresh != nil {
		if newTok, rerr := c.refresh(); newTok != "" && rerr == nil {
			c.setToken(newTok)
			return c.postMeasure(path, body, timeout)
		}
	}
	if resp.StatusCode != http.StatusOK {
		return nil, httpError(resp.StatusCode, out)
	}
	return out, nil
}

func (c *client) doWithBody(method, path string, needAuth bool, body []byte) ([]byte, error) {
	out, code, err := c.raw(method, path, needAuth, body)
	if err == nil {
		return out, nil
	}
	newTok, rerr := c.recoverToken(needAuth, code)
	if newTok == "" {
		if rerr != nil {
			return nil, fmt.Errorf("%v（%v）", err, rerr)
		}
		return nil, err
	}
	c.setToken(newTok)
	out, _, err = c.raw(method, path, needAuth, body)
	if err != nil {
		return nil, err
	}
	return out, nil
}

// recoverToken 在鉴权失败时尝试重新取得 Token，成功返回新 Token。
func (c *client) recoverToken(needAuth bool, code int) (string, error) {
	if !needAuth || code != http.StatusUnauthorized || c.refresh == nil {
		return "", nil
	}
	tok, err := c.refresh()
	if err != nil || tok == "" {
		if err == nil {
			err = errors.New("未取得 Token")
		}
		return "", fmt.Errorf("Token 已失效，且无法自动同步：%w", err)
	}
	return tok, nil
}

// httpError 把服务端返回的 JSON 错误信息带出来，便于界面直接显示失败原因。
func httpError(code int, body []byte) error {
	msg := strings.TrimSpace(string(body))
	var payload struct {
		Error string `json:"error"`
	}
	if json.Unmarshal(body, &payload) == nil && payload.Error != "" {
		msg = payload.Error
	}
	if len(msg) > 160 {
		msg = msg[:160] + "…"
	}
	return fmt.Errorf("HTTP %d: %s", code, msg)
}

func (c *client) do(method, path string, needAuth bool) ([]byte, error) {
	return c.doWithBody(method, path, needAuth, nil)
}

func (c *client) raw(method, path string, needAuth bool, body []byte) ([]byte, int, error) {
	var reader io.Reader
	if body != nil {
		reader = bytes.NewReader(body)
	}
	req, err := http.NewRequest(method, strings.TrimRight(c.base, "/")+path, reader)
	if err != nil {
		return nil, 0, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if needAuth {
		if tok := c.token(); tok != "" {
			req.Header.Set("Authorization", "Bearer "+tok)
		}
	}
	resp, err := c.hc.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	out, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, resp.StatusCode, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, resp.StatusCode, httpError(resp.StatusCode, out)
	}
	return out, resp.StatusCode, nil
}

const tabOverview = "概览"
const tabRunLog = "运行日志"
const tabAccess = "接入信息"
const tabSettings = "设置"

// 运行日志页的三种视图：本次运行 / 最近 24 小时 / 一键安装日志。
const (
	logModeRestart = "restart"
	logMode24h     = "24h"
	logModeInstall = "install"
)

type ui struct {
	win        fyne.Window
	statusDot  *widget.RichText
	statusLn   *widget.Label
	devSummary *widget.Label
	devList    *fyne.Container
	urlEntry   *widget.Entry
	tokenDev   *widget.Entry
	ctlResult  *widget.Label
	trayHint   *widget.Label
	verLabel   *widget.Label
	logView    *widget.Entry
	logScroll  *container.Scroll
	logMu      sync.Mutex
	logText    string
	logHint    *widget.Label
	logModeBtn *widget.Button
	tabs       *container.AppTabs

	// 本机服务端缺失时的一键安装入口
	installBox   *fyne.Container
	installHint  *widget.Label
	installBtn   *widget.Button
	findBtn      *widget.Button
	installBusy  atomic.Bool
	installOffer string

	// 连不上时自动找回服务端实际监听端口（带冷却，避免频繁扫描）
	recoverBusy atomic.Bool
	recoverMu   sync.Mutex
	lastRecover time.Time

	// 窗口控制条（部分桌面环境标题栏只有关闭按钮）
	winHint *widget.Label
	trayBtn *widget.Button

	// 概览页的结果提示：服务启停与设备操作的结果必须显示在触发它的页面上，
	// 否则用户点了按钮却看不到反馈。
	svcResult *widget.Label
	devResult *widget.Label

	// 一键安装日志：安装过程逐条记录，可在"运行日志"页查看
	installLogBtn  *widget.Button
	installLogMu   sync.Mutex
	installLogText string

	// 设置页控件
	setListen    *widget.Entry
	setToken     *widget.Entry
	setRate      *widget.Entry
	setRetention *widget.Entry
	setOnline    *widget.Entry
	setMirror    *widget.Entry
	setAutoChk   *widget.Check
	setAutoApply *widget.Check
	setResult    *widget.Label
	setSaveBtn   *widget.Button
	setLoaded    bool

	mu           sync.Mutex
	conf         guiConf
	cli          *client
	tokSync      tokenSync
	quit         chan struct{}
	once         sync.Once
	lastStatusTx string
	lastDevSig   string
	logMode      string // "restart" 只看本次运行（默认） | "24h" 最近 24 小时

	// 最近一次 /health 是否可达：离线时放慢轮询并暂停设备轮询，减少无效请求；
	// 恢复在线时立即刷新一次设备列表。
	online atomic.Bool

	// 运行日志页是否为当前活动标签：仅在该页可见时自动刷新日志，避免后台无谓调用 journalctl。
	logTabActive atomic.Bool
	// 是否有一次 journalctl 读取正在进行：防止自动刷新与手动刷新叠加，造成卡顿。
	logBusy atomic.Bool
}

func main() {
	// 触控终端等设备的 EDID 常虚标 DPI，Fyne 自动缩放会把界面放得过大；
	// 默认固定 1 倍缩放，确有放大需求的用户可用 FYNE_SCALE 显式设置。
	if os.Getenv("FYNE_DISABLE_DPI_DETECTION") == "" {
		os.Setenv("FYNE_DISABLE_DPI_DETECTION", "true")
	}
	if os.Getenv("FYNE_SCALE") == "" {
		os.Setenv("FYNE_SCALE", "1")
	}
	minimized := false
	// MUGSHOT_GUI_NO_TRAY=1 或 --no-tray 可完全跳过托盘（排查托盘/DBus 相关卡顿时用）。
	noTray := os.Getenv("MUGSHOT_GUI_NO_TRAY") != ""
	for _, arg := range os.Args[1:] {
		switch arg {
		case "--minimized", "-minimized":
			minimized = true
		case "--no-tray", "-no-tray":
			noTray = true
		}
	}
	if msg := displayProblem(); msg != "" {
		// 无图形会话时 Fyne 会直接崩在驱动初始化里，用户只看到"双击没反应"；
		// 这里提前退出并打印可操作的原因，配合启动器写入的日志便于排查。
		fmt.Fprintln(os.Stderr, msg)
		os.Exit(1)
	}
	// 元信息：ID 与安装包 desktop 文件基名一致；Name 保持 ASCII，避免中文经桌面
	// 环境属性传递时被按 Latin1 误解码成乱码（界面内文案、托盘与通知仍用中文）。
	app.SetMetadata(fyne.AppMetadata{ID: "mugshot-gui", Name: "Mugshot Server"})
	// AppID 与安装包的 mugshot-gui.desktop 基名保持一致：系统通知/任务栏按
	// AppID 匹配 desktop 文件，才能显示正确的应用名（而不是裸 AppID 字符串）。
	a := app.NewWithID("mugshot-gui")
	// 通知图标走 Fyne 缓存到 ~/.cache/fyne/<id>/icon.png 的 PNG 文件；这里必须给
	// 真 PNG 资源，否则会把 SVG 字节写成 .png，通知服务解码失败、图标显示空白。
	a.SetIcon(fyne.NewStaticResource("mugshot.png", iconPNG))

	u := &ui{quit: make(chan struct{})}
	if c, ok := loadConf(); ok {
		u.conf = c
	}
	if u.conf.ServerURL == "" {
		// 无配置时默认连接本机服务，保证首次启动界面可用
		u.conf.ServerURL = "http://127.0.0.1:8080"
	}
	u.cli = u.newClient()

	w := a.NewWindow(windowTitle)
	w.Resize(fyne.NewSize(620, 720))
	u.win = w
	w.SetContent(u.build())
	// 已有连接配置时回填显示，方便查看与复制
	u.urlEntry.SetText(u.conf.ServerURL)
	if u.conf.PluginToken != "" {
		u.tokenDev.SetText(u.conf.PluginToken)
	}

	// 与本机服务端同机时自动读取统一 Token。
	// 服务端换过 Token 后本地缓存的旧值会让所有鉴权请求失败，
	// 启动时重读一次即可自动恢复，不必再让用户手工复制。
	go func() {
		_, err := u.refreshTokenForClient()
		fyne.Do(func() {
			if err != nil {
				if u.pluginToken() == "" {
					u.ctlResult.SetText("未自动获取到 Token（仅限与本机服务端同机），请在\"接入信息\"页手动填写")
				}
				return
			}
			u.ctlResult.SetText("已自动读取本机服务 Token")
		})
	}()

	u.startPolling()

	// 托盘：先用带超时的探测确认会话总线与 StatusNotifier 宿主都健康，
	// 再在主线程安装。安装必须在 ShowAndRun 之前完成——Fyne 只在进入事件
	// 循环时启动托盘，放在之后安装会让托盘永远不出现，窗口一旦隐藏就再
	// 也调不出来。探测本身有 2 秒硬超时，宿主半死不活时直接放弃托盘，
	// 避免注册托盘项的同步 DBus 调用把界面拖成"无响应"。
	//
	// 先按"无托盘"兜底：关闭窗口即退出，不会出现窗口藏起来却找不到的情况。
	w.SetCloseIntercept(func() {
		u.stop()
		w.Close()
	})
	if noTray {
		if u.trayBtn != nil {
			u.trayBtn.Disable()
		}
		if u.trayHint != nil {
			u.trayHint.SetText("已按 --no-tray / MUGSHOT_GUI_NO_TRAY 跳过托盘，关闭窗口将退出程序。")
		}
	} else if !trayAvailable() {
		if u.trayBtn != nil {
			u.trayBtn.Disable()
		}
		if u.trayHint != nil {
			u.trayHint.SetText("当前桌面会话的系统托盘不可用（DBus / StatusNotifier 宿主无响应），关闭窗口将退出程序。")
		}
	} else if u.setupTray(a, w) {
		if u.trayBtn != nil {
			u.trayBtn.Enable()
		}
		if u.trayHint != nil {
			u.trayHint.SetText("托盘已启用：关闭窗口只隐藏，托盘菜单可显示窗口、重启/停止/启动服务。")
		}
		w.SetCloseIntercept(func() { w.Hide() })
		ensureAutostart()
		if minimized {
			// --minimized：登录自启动直接收进托盘，不弹主窗口。
			// 必须等窗口真正显示之后再隐藏（ShowAndRun 内部会先 Show），
			// 否则等于 Hide 一个还没显示的窗口，登录时窗口照样弹出来。
			a.Lifecycle().SetOnStarted(func() { w.Hide() })
		}
	}

	// 界面心跳看门狗：主线程若被某个同步调用挂住（典型表现是弹"无响应"），
	// 会往 stderr（启动器写入 ~/.cache/mugshot/gui.log）留一行记录，便于排查。
	go u.uiHeartbeatWatchdog()

	w.ShowAndRun()
}

// uiHeartbeatWatchdog 每 3 秒给界面线程排一个"回声"任务，若连续多轮没有回声，
// 说明界面线程被阻塞，向 stderr 打一行提示（正常运行永远不会打印）。
func (u *ui) uiHeartbeatWatchdog() {
	const period = 3 * time.Second
	var sent, acked atomic.Int64
	stalled := false
	for {
		select {
		case <-u.quit:
			return
		case <-time.After(period):
		}
		now := time.Now().UnixNano()
		sent.Store(now)
		fyne.Do(func() { acked.Store(now) })

		select {
		case <-u.quit:
			return
		case <-time.After(2 * period):
		}
		if acked.Load() < sent.Load() {
			if !stalled {
				stalled = true
				fmt.Fprintln(os.Stderr, "[gui] 界面线程超过 6 秒没有响应，可能卡在同步调用（DBus/systemctl/文件 IO）上")
			}
			continue
		}
		stalled = false
	}
}

// setupTray 把窗口收进系统托盘，托盘菜单提供"显示主窗口"与"退出"。
// 设置托盘菜单后，Fyne 在关闭最后一个窗口时不再退出应用，
// 配合关闭拦截即可实现"关窗即最小化到托盘、后台继续运行"。
// 调用前需已通过 trayAvailable() 确认会话总线可达。
// 返回是否成功启用托盘。
func (u *ui) setupTray(a fyne.App, w fyne.Window) bool {
	desk, ok := a.(desktop.App)
	if !ok {
		return false
	}
	desk.SetSystemTrayIcon(fyne.NewStaticResource("mugshot.png", iconPNG))

	apply := func(status string) {
		statusItem := fyne.NewMenuItem(status, nil)
		statusItem.Disabled = true
		show := fyne.NewMenuItem("显示主窗口", func() {
			w.Show()
			w.RequestFocus()
		})
		// 托盘里直接控制 systemd 服务，不必先打开窗口再进设置页。
		// Fyne 的托盘点击回调本身已切回界面线程（runOnMain），这里直接调用即可。
		restart := fyne.NewMenuItem("重启服务", func() { u.controlService("restart", "重启服务") })
		stop := fyne.NewMenuItem("停止服务", func() { u.controlService("stop", "停止服务") })
		start := fyne.NewMenuItem("启动服务", func() { u.controlService("start", "启动服务") })
		quit := fyne.NewMenuItem("退出", func() {
			u.stop()
			a.Quit()
		})
		// IsQuit 让 Fyne 复用这一项作为退出入口，避免自动追加一个英文 Quit 菜单项。
		quit.IsQuit = true
		desk.SetSystemTrayMenu(fyne.NewMenu("Mugshot",
			statusItem,
			fyne.NewMenuItemSeparator(),
			show,
			fyne.NewMenuItemSeparator(),
			restart, stop, start,
			fyne.NewMenuItemSeparator(),
			quit,
		))
	}
	apply("服务状态：检测中…")

	// 托盘菜单里的服务状态随健康检查结果刷新，开着窗口时也能一眼看到服务是否在跑。
	// 这里在后台 goroutine 里直接下发菜单（同步 DBus 调用），且只在状态翻转时才
	// 重发，既不会把界面线程卡住，也不会每 10 秒白做一次 DBus 往返。
	go func() {
		ticker := time.NewTicker(10 * time.Second)
		defer ticker.Stop()
		last := ""
		for {
			select {
			case <-u.quit:
				return
			case <-ticker.C:
				status := "服务状态：未运行"
				if u.online.Load() {
					status = "服务状态：运行中"
				}
				if status == last {
					continue
				}
				last = status
				apply(status)
			}
		}
	}()
	return true
}

// controlService 通过 pkexec + systemctl 控制 mugshot-server，并在界面上反馈结果。
// 托盘菜单与设置页按钮共用同一入口，保证行为一致。
func (u *ui) controlService(action, label string) {
	// Windows 没有 pkexec/systemctl，服务进程由 start-server.bat 管理
	if runtime.GOOS == "windows" {
		msg := "Windows 下请用 start-server.bat 启动或关闭 mugshot-server.exe（GUI 暂不托管服务进程）"
		if u.svcResult != nil {
			u.svcResult.SetText(msg)
		}
		return
	}
	// 结果提示必须出现在点击按钮的概览页，否则用户看不到反馈
	setResult := func(msg string) {
		if u.svcResult != nil {
			u.svcResult.SetText(msg)
		}
	}
	setResult("正在" + label + "……（如弹出授权窗口请确认）")
	go func() {
		args := []string{"systemctl", action, "mugshot-server"}
		if os.Geteuid() != 0 {
			args = append([]string{"pkexec"}, args...)
		}
		out, err := exec.Command(args[0], args[1:]...).CombinedOutput()
		msg := label + "完成"
		if err != nil {
			msg = label + "失败：" + strings.TrimSpace(string(out))
		}
		fyne.Do(func() {
			setResult(msg)
			// 窗口可能收在托盘里，用系统通知告知结果
			fyne.CurrentApp().SendNotification(fyne.NewNotification("Mugshot", msg))
		})
	}()
}

// stop 通知所有轮询协程退出（只触发一次）。
func (u *ui) stop() {
	u.once.Do(func() { close(u.quit) })
}

func (u *ui) newClient() *client {
	u.mu.Lock()
	defer u.mu.Unlock()
	return &client{
		base:    u.conf.ServerURL,
		tok:     u.conf.PluginToken,
		hc:      &http.Client{Timeout: 4 * time.Second},
		refresh: u.refreshTokenForClient,
	}
}

// client 读取当前客户端。cli 会被轮换（Token 同步、配置变更），
// 读取时统一加锁，避免轮询线程与界面线程并发读写。
func (u *ui) client() *client {
	u.mu.Lock()
	defer u.mu.Unlock()
	return u.cli
}

// pluginToken 读取当前保存的 Token，供界面线程判断是否已拿到令牌。
func (u *ui) pluginToken() string {
	u.mu.Lock()
	defer u.mu.Unlock()
	return u.conf.PluginToken
}

// serverURL 读取当前保存的服务端地址。
func (u *ui) serverURL() string {
	u.mu.Lock()
	defer u.mu.Unlock()
	return u.conf.ServerURL
}

func (u *ui) setClient(c *client) {
	u.mu.Lock()
	u.cli = c
	u.mu.Unlock()
}

func (u *ui) applyConf(c guiConf) {
	u.mu.Lock()
	u.conf = c
	u.mu.Unlock()
	u.setClient(u.newClient())
	u.urlEntry.SetText(c.ServerURL)
	u.tokenDev.SetText(c.PluginToken)
	_ = saveConf(c)
}

// applyToken 保存新 Token、切换客户端并落盘。
// 这一步放在调用线程完成：界面渲染在无 GPU 的设备上可能耗时数秒，
// Token 自愈的落盘不能等界面线程，否则重启后又会拿旧 Token 回来。
func (u *ui) applyToken(tok string) {
	u.mu.Lock()
	u.conf.PluginToken = tok
	c := u.conf
	u.mu.Unlock()
	u.setClient(u.newClient())
	_ = saveConf(c)
}

// updateToken 服务端 Token 变化（轮换/修改）后同步本地状态与连接，只能在界面线程调用。
func (u *ui) updateToken(tok string) {
	u.applyToken(tok)
	u.tokenDev.SetText(tok)
	if u.setToken != nil {
		u.setToken.SetText(tok)
	}
}

// tokenSync 记录最近一次 Token 自动同步的结果。
// 服务端不可达时每轮轮询都会触发 401 自愈，冷却几秒可避免重复请求。
type tokenSync struct {
	mu      sync.Mutex
	lastTry time.Time
	lastErr error
}

// refreshTokenFromLocal 从本机服务端免授权读取统一 Token。
// 服务端换过 Token 后，GUI 与插件手里的旧值会失效，这条路径负责自动恢复。
func (u *ui) refreshTokenFromLocal() (string, error) {
	u.tokSync.mu.Lock()
	defer u.tokSync.mu.Unlock()
	if u.tokSync.lastErr != nil && time.Since(u.tokSync.lastTry) < 5*time.Second {
		return "", u.tokSync.lastErr
	}
	u.tokSync.lastTry = time.Now()
	u.tokSync.lastErr = nil

	u.mu.Lock()
	base := u.conf.ServerURL
	u.mu.Unlock()
	host := ""
	if pu, err := url.Parse(base); err == nil {
		host = pu.Hostname()
	}
	if !isLocalHost(host) {
		u.tokSync.lastErr = errors.New("服务端不在本机，无法自动读取 Token")
		return "", u.tokSync.lastErr
	}
	var lastErr error
	for _, b := range localBaseCandidates(base) {
		tok, err := fetchLocalToken(b)
		if err == nil && tok != "" {
			return tok, nil
		}
		if err != nil {
			lastErr = err
		}
	}
	if lastErr == nil {
		lastErr = errors.New("未取得 Token")
	}
	u.tokSync.lastErr = lastErr
	return "", lastErr
}

// refreshTokenForClient 是客户端 401 时的自愈回调：后台线程里取回新 Token。
// Token 先在当前线程落盘并切到新客户端，界面上的输入框再回主线程更新。
func (u *ui) refreshTokenForClient() (string, error) {
	tok, err := u.refreshTokenFromLocal()
	if err != nil {
		return "", err
	}
	u.applyToken(tok)
	fyne.Do(func() { u.updateToken(tok) })
	return tok, nil
}

// randomToken 生成 48 位十六进制 Token（与服务端默认格式一致）。
func randomToken() string {
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return ""
	}
	return hex.EncodeToString(buf)
}

// adminSettingsResp 对应服务端 GET /admin/config 的返回。
type adminSettingsResp struct {
	OK               bool   `json:"ok"`
	Listen           string `json:"listen"`
	Token            string `json:"token"`
	ReportRatePerMin int    `json:"report_rate_per_min"`
	RetentionDays    int    `json:"retention_days"`
	OnlineTimeoutSec int    `json:"online_timeout_sec"`
	GithubMirror     string `json:"github_mirror"`
	UpdateAutoCheck  bool   `json:"update_auto_check"`
	UpdateAutoApply  bool   `json:"update_auto_apply"`
}

// refreshSettings 首次切到设置页时读取服务端当前设置回填表单。
func (u *ui) refreshSettings() {
	if u.setLoaded {
		return
	}
	u.setResult.SetText("正在读取服务端设置……")
	cli := u.client()
	go func() {
		data, err := cli.get("/admin/config", true)
		fyne.Do(func() {
			if err != nil {
				u.setLoaded = false
				u.setSaveBtn.Disable()
				u.setResult.SetText("读取服务端设置失败：" + err.Error() + "。请点\"重新读取\"重试（GUI 与服务端同机时会自动同步 Token）")
				return
			}
			var s adminSettingsResp
			if json.Unmarshal(data, &s) != nil || !s.OK {
				u.setSaveBtn.Disable()
				u.setResult.SetText("读取服务端设置失败：响应格式异常")
				return
			}
			u.setListen.SetText(s.Listen)
			u.setToken.SetText(s.Token)
			u.setRate.SetText(strconv.Itoa(s.ReportRatePerMin))
			u.setRetention.SetText(strconv.Itoa(s.RetentionDays))
			u.setOnline.SetText(strconv.Itoa(s.OnlineTimeoutSec))
			u.setMirror.SetText(s.GithubMirror)
			u.setAutoChk.SetChecked(s.UpdateAutoCheck)
			u.setAutoApply.SetChecked(s.UpdateAutoApply)
			u.setLoaded = true
			u.setSaveBtn.Enable()
			u.setResult.SetText("已读取服务端当前配置")
		})
	}()
}

// saveSettingsInt 从表单解析数值项，解析失败返回错误提示。
func saveSettingsInt(text, name string, lo, hi int) (int, string, bool) {
	v, err := strconv.Atoi(strings.TrimSpace(text))
	if err != nil || v < lo || v > hi {
		return 0, fmt.Sprintf("%s 需为 %d-%d 的数字", name, lo, hi), false
	}
	return v, "", true
}

// saveSettings 把表单提交到 POST /admin/config。
func (u *ui) saveSettings() {
	rate, msg, ok := saveSettingsInt(u.setRate.Text, "上报上限", 1, 100000)
	if !ok {
		u.setResult.SetText(msg)
		return
	}
	retention, msg, ok := saveSettingsInt(u.setRetention.Text, "数据保留天数", 1, 3650)
	if !ok {
		u.setResult.SetText(msg)
		return
	}
	online, msg, ok := saveSettingsInt(u.setOnline.Text, "离线判定秒数", 5, 86400)
	if !ok {
		u.setResult.SetText(msg)
		return
	}
	tok := strings.TrimSpace(u.setToken.Text)
	if len(tok) < 6 || len(tok) > 128 || strings.ContainsAny(tok, " \t\r\n") {
		u.setResult.SetText("Token 需为 6-128 位且不含空白字符")
		return
	}
	u.setResult.SetText("正在保存……")
	cli := u.client()
	req := map[string]any{
		"listen":              strings.TrimSpace(u.setListen.Text),
		"token":               tok,
		"report_rate_per_min": rate,
		"retention_days":      retention,
		"online_timeout_sec":  online,
		"github_mirror":       strings.TrimSpace(u.setMirror.Text),
		"update_auto_check":   u.setAutoChk.Checked,
		"update_auto_apply":   u.setAutoApply.Checked,
	}
	go func() {
		data, err := cli.postJSON("/admin/config", req)
		fyne.Do(func() {
			if err != nil {
				u.setResult.SetText("保存失败：" + err.Error())
				return
			}
			var resp struct {
				OK              bool   `json:"ok"`
				RestartRequired bool   `json:"restart_required"`
				Listen          string `json:"listen"`
				ListenChanged   bool   `json:"listen_changed"`
				Note            string `json:"note"`
			}
			if json.Unmarshal(data, &resp) != nil || !resp.OK {
				note := resp.Note
				if note == "" {
					note = "响应格式异常"
				}
				u.setResult.SetText("保存失败：" + note)
				return
			}
			if tok != cli.token() {
				u.updateToken(tok)
			}
			txt := resp.Note
			if txt == "" {
				txt = "已保存并即时生效"
			}
			if resp.RestartRequired {
				txt += "，请到概览页点击\"重启服务\""
			}
			// 端口改了以后接入信息页的地址自动跟着变，并实测新端口是否真的在监听
			if resp.ListenChanged && resp.Listen != "" {
				old := u.serverURL()
				u.syncServerURL(resp.Listen)
				newURL := u.serverURL()
				u.setResult.SetText(txt + "，正在确认新端口……")
				go u.verifyPortSwitch(old, newURL)
				return
			}
			u.setResult.SetText(txt)
		})
	}()
}

// verifyPortSwitch 换端口后实测新地址：服务端没在新端口响应时把连接地址改回原值，
// 否则界面会一直卡在 connection refused，且没有任何线索。
func (u *ui) verifyPortSwitch(oldURL, newURL string) {
	if newURL == "" || newURL == oldURL {
		return
	}
	for i := 0; i < 5; i++ {
		time.Sleep(time.Second)
		if probeServer(newURL) {
			fyne.Do(func() {
				u.setResult.SetText("监听端口已切换到 " + newURL + "，连接正常")
			})
			return
		}
	}
	fyne.Do(func() {
		u.setServerURL(oldURL)
		u.setResult.SetText(fmt.Sprintf("服务端没有在 %s 上响应（可能重启后端口被占用或配置未写入），已把连接地址改回 %s；可到\"运行日志\"页查看原因。", newURL, oldURL))
	})
}

// syncServerURL 端口热切换后同步"接入信息"页里的服务端地址。
// 只换端口，主机名保持用户填写的那个（例如 127.0.0.1 或局域网 IP）。
func (u *ui) syncServerURL(listen string) {
	u.setServerURL(replaceURLPort(u.serverURL(), listen))
}

// setServerURL 直接把连接地址换成新值并落盘（界面线程调用）。
func (u *ui) setServerURL(newURL string) {
	if newURL == "" || newURL == u.serverURL() {
		return
	}
	u.mu.Lock()
	u.conf.ServerURL = newURL
	c := u.conf
	u.mu.Unlock()
	u.setClient(u.newClient())
	if u.urlEntry != nil {
		u.urlEntry.SetText(newURL)
	}
	_ = saveConf(c)
	// 地址变了，设置页下次打开要重新读服务端当前配置
	u.setLoaded = false
}

// rotateToken 生成新 Token 并立即在服务端启用：旧 Token 立刻失效，
// App 与插件需要同步填入新 Token。
func (u *ui) rotateToken() {
	tok := randomToken()
	if tok == "" {
		u.setResult.SetText("生成 Token 失败，请重试")
		return
	}
	u.setResult.SetText("正在生成新 Token……")
	cli := u.client()
	go func() {
		data, err := cli.postJSON("/admin/config", map[string]any{"token": tok})
		fyne.Do(func() {
			if err != nil {
				u.setResult.SetText("生成失败：" + err.Error())
				return
			}
			var resp struct {
				OK   bool   `json:"ok"`
				Note string `json:"note"`
			}
			if json.Unmarshal(data, &resp) != nil || !resp.OK {
				note := resp.Note
				if note == "" {
					note = "响应格式异常"
				}
				u.setResult.SetText("生成失败：" + note)
				return
			}
			u.setToken.SetText(tok)
			u.updateToken(tok)
			u.setResult.SetText("新 Token 已启用，旧 Token 立即失效，请把新 Token 同步到 App 与插件")
		})
	}()
}

func dotStyle(on bool) widget.RichTextStyle {
	if on {
		return widget.RichTextStyle{ColorName: theme.ColorNameSuccess, Inline: true}
	}
	return widget.RichTextStyle{ColorName: theme.ColorNameError, Inline: true}
}

// setDot 更新状态圆点；内容不变时跳过重绘（低端设备上重绘代价高）。
func (u *ui) setDot(run bool) {
	txt, st := "● 离线", dotStyle(false)
	if run {
		txt, st = "● 运行中", dotStyle(true)
	}
	if seg, ok := u.statusDot.Segments[0].(*widget.TextSegment); ok && seg.Text == txt {
		return
	}
	u.statusDot.Segments[0] = &widget.TextSegment{Text: txt, Style: st}
	u.statusDot.Refresh()
}

func (u *ui) build() fyne.CanvasObject {
	// ---- 概览页 ----
	u.statusDot = widget.NewRichText(&widget.TextSegment{Text: "● 检查中", Style: widget.RichTextStyle{Inline: true}})
	u.statusLn = widget.NewLabel("—")
	u.statusLn.Wrapping = fyne.TextWrapWord

	svcBtn := func(text, action string) *widget.Button {
		return widget.NewButton(text, func() { u.controlService(action, text) })
	}

	u.trayHint = widget.NewLabel("")
	u.trayHint.Wrapping = fyne.TextWrapWord

	// 本机服务端未安装时的一键安装入口：只下载了 GUI 的用户不必再手动找 deb
	u.installHint = widget.NewLabel(defaultInstallHint)
	u.installHint.Wrapping = fyne.TextWrapWord
	u.installBtn = widget.NewButton("一键安装本机服务端", func() { u.installServer() })
	u.findBtn = widget.NewButton("查找服务端实际端口", func() { go u.tryRecover(true) })
	u.findBtn.Hide()
	u.installBox = container.NewVBox(u.installHint, u.installBtn, u.findBtn)
	u.installBox.Hide()

	u.svcResult = widget.NewLabel("")
	u.svcResult.Wrapping = fyne.TextWrapWord

	statusCard := widget.NewCard("服务状态", "", container.NewVBox(
		container.NewVBox(u.statusDot, u.statusLn),
		container.NewHBox(svcBtn("重启服务", "restart"), svcBtn("停止服务", "stop"), svcBtn("启动服务", "start")),
		u.svcResult,
		u.installBox,
		u.trayHint,
	))

	u.devSummary = widget.NewLabel("设备：—")
	u.devSummary.Wrapping = fyne.TextWrapWord
	u.devList = container.NewVBox()
	u.devResult = widget.NewLabel("")
	u.devResult.Wrapping = fyne.TextWrapWord
	devicesCard := widget.NewCard("设备", "", container.NewVBox(u.devSummary, u.devList, u.devResult))

	overview := newDragScroll(container.NewVBox(statusCard, devicesCard))

	// ---- 运行日志页（页内展示，切换到本页即加载最新） ----
	u.logHint = widget.NewLabel(logHintRestart)
	u.logHint.Wrapping = fyne.TextWrapWord
	u.logMode = logModeRestart
	u.logModeBtn = widget.NewButton("查看最近 24 小时", u.toggleLogMode)
	logRefresh := widget.NewButton("刷新", func() {
		if u.logMode == logModeInstall {
			u.showInstallLogView()
			return
		}
		u.refreshRunLog()
	})
	u.installLogBtn = widget.NewButton("查看安装日志", u.showInstallLogView)
	u.logView = widget.NewMultiLineEntry()
	u.logView.Wrapping = fyne.TextWrapBreak
	u.logView.TextStyle = fyne.TextStyle{Monospace: true}
	u.logView.SetText("切换到本页时自动加载")
	u.logScroll = newDragScroll(u.logView)
	logPage := container.NewBorder(
		container.NewVBox(
			widget.NewCard("运行日志", "", container.NewVBox(u.logHint,
				container.NewHBox(u.logModeBtn, u.installLogBtn, logRefresh))),
		),
		nil, nil, nil,
		u.logScroll,
	)

	// ---- 接入信息页 ----
	note := widget.NewLabel("设备、插件与本管理界面共用同一个 Token；GUI 与服务端同机时会自动读取，可直接复制给 App 和插件。在\"设置\"页改过监听端口后，这里的地址会自动同步成新端口。")
	note.Wrapping = fyne.TextWrapWord
	note.TextStyle = fyne.TextStyle{Italic: true}

	u.urlEntry = widget.NewEntry()
	u.urlEntry.SetPlaceHolder("http://127.0.0.1:8080")
	u.tokenDev = widget.NewEntry()
	u.tokenDev.SetPlaceHolder("与本机服务端同机时自动读取")

	saveBtn := widget.NewButton("保存连接信息", func() {
		c := guiConf{ServerURL: strings.TrimSpace(u.urlEntry.Text), PluginToken: strings.TrimSpace(u.tokenDev.Text)}
		if c.ServerURL == "" {
			u.ctlResult.SetText("地址不能为空")
			return
		}
		u.applyConf(c)
		u.setLoaded = false
		if c.PluginToken != "" {
			u.ctlResult.SetText("连接信息已保存")
			return
		}
		// 未填 Token 时尝试从本机服务端免授权读取
		go func() {
			tok, err := u.refreshTokenFromLocal()
			fyne.Do(func() {
				if err != nil {
					u.ctlResult.SetText("连接信息已保存；未自动获取到 Token（仅限与本机服务端同机），请在\"接入信息\"页手动填写")
					return
				}
				u.updateToken(tok)
				u.ctlResult.SetText("连接信息已保存，已自动读取本机服务 Token")
			})
		}()
	})
	copyToken := widget.NewButton("复制 Token", func() {
		fyne.CurrentApp().Clipboard().SetContent(strings.TrimSpace(u.tokenDev.Text))
	})

	u.ctlResult = widget.NewLabel("")
	u.ctlResult.Wrapping = fyne.TextWrapWord
	u.verLabel = widget.NewLabel("")

	verBtn := widget.NewButton("检查更新", func() { u.checkUpdate() })
	updBtn := widget.NewButton("手动更新服务端", func() {
		if strings.TrimSpace(u.tokenDev.Text) == "" {
			u.verLabel.SetText("未配置 Token，无法触发更新")
			return
		}
		dialog.NewConfirm("手动更新服务端",
			"将由服务端下载最新版本、替换自身二进制并重启，期间服务会短暂中断。\n要继续吗？",
			func(ok bool) {
				if ok {
					go u.doUpdate()
				}
			}, u.win).Show()
	})

	tokenCard := widget.NewCard("接入信息", "", container.NewVBox(
		note,
		container.NewBorder(nil, nil, widget.NewLabel("地址"), nil, u.urlEntry),
		container.NewBorder(nil, nil, widget.NewLabel("Token"), copyToken, u.tokenDev),
		saveBtn,
	))
	updateNote := widget.NewLabel("手动更新：点「手动更新服务端」由服务端下载新版本并重启。「自动更新」开关在\"设置\"页，打开后服务端发现新版本会自动下载并重启。\n注意：deb 安装时 /usr 只读（systemd ProtectSystem=strict），自更新会被拒绝，这种装法请用 apt 升级 deb；install.sh 装到 /opt/mugshot 的不受影响。")
	updateNote.Wrapping = fyne.TextWrapWord
	updateNote.TextStyle = fyne.TextStyle{Italic: true}
	maintCard := widget.NewCard("更新", "", container.NewVBox(
		container.NewHBox(verBtn, updBtn),
		updateNote,
		u.verLabel,
		u.ctlResult,
	))
	tokenPage := newDragScroll(container.NewVBox(tokenCard, maintCard))

	// ---- 设置页（服务端参数，保存在服务端配置文件中） ----
	setHint := widget.NewLabel("以下设置写入服务端配置文件并即时生效，无需重启服务：\"监听地址\"改端口后服务立即切换到新端口，\"接入信息\"页地址会自动同步。\"生成新 Token\"会立即换发新令牌，旧令牌立刻失效，App 与插件需同步更新。数据目录、GitHub 仓库等仍需在 /etc/mugshot/config.json 中修改。")
	setHint.Wrapping = fyne.TextWrapWord
	setHint.TextStyle = fyne.TextStyle{Italic: true}

	u.setListen = widget.NewEntry()
	u.setListen.SetPlaceHolder(":8080")
	u.setToken = widget.NewEntry()
	u.setRate = widget.NewEntry()
	u.setRate.SetPlaceHolder("30")
	u.setRetention = widget.NewEntry()
	u.setRetention.SetPlaceHolder("7")
	u.setOnline = widget.NewEntry()
	u.setOnline.SetPlaceHolder("120")
	u.setMirror = widget.NewEntry()
	u.setMirror.SetPlaceHolder("https://ghfast.top（可留空）")
	u.setAutoChk = widget.NewCheck("启动时自动检查更新", nil)
	u.setAutoApply = widget.NewCheck("发现新版本后自动下载并重启服务（自动更新）", nil)

	form := widget.NewForm()
	form.Append("监听地址", u.setListen)
	form.Append("Token", u.setToken)
	form.Append("上报上限（次/分钟）", u.setRate)
	form.Append("数据保留（天）", u.setRetention)
	form.Append("离线判定（秒）", u.setOnline)
	form.Append("下载镜像", u.setMirror)
	form.Append("", u.setAutoChk)
	form.Append("", u.setAutoApply)

	genTokBtn := widget.NewButton("生成新 Token", func() {
		u.rotateToken()
	})
	u.setSaveBtn = widget.NewButton("保存设置", func() { u.saveSettings() })
	u.setSaveBtn.Disable()
	setReloadBtn := widget.NewButton("重新读取", func() {
		u.setLoaded = false
		u.refreshSettings()
	})

	u.setResult = widget.NewLabel("")
	u.setResult.Wrapping = fyne.TextWrapWord

	settingsPage := newDragScroll(container.NewVBox(
		widget.NewCard("服务端设置", "", container.NewVBox(
			setHint,
			form,
			container.NewHBox(u.setSaveBtn, genTokBtn, setReloadBtn),
			u.setResult,
		)),
	))

	u.tabs = container.NewAppTabs(
		container.NewTabItem(tabOverview, overview),
		container.NewTabItem(tabRunLog, logPage),
		container.NewTabItem(tabAccess, tokenPage),
		container.NewTabItem(tabSettings, settingsPage),
	)
	// 切到运行日志页立即加载最新日志并标记为活动页（触发 5s 自动刷新）；
	// 首次切到设置页时读取当前值。
	u.tabs.OnSelected = func(t *container.TabItem) {
		if t.Text == tabRunLog {
			u.logTabActive.Store(true)
			u.refreshRunLog()
		} else {
			u.logTabActive.Store(false)
		}
		if t.Text == tabSettings {
			u.refreshSettings()
		}
	}

	// ---- 窗口控制条（仅在系统标题栏缺按钮时才显示）----
	// 桌面标题栏本来就带最小化/最大化时，用系统那套就好（和 QQ 一样：
	// 点一下最大化、再点一下还原，最小化就进后台）；只有精简 WM 的标题栏
	// 只剩一个关闭按钮时，这里才补一条自绘控制栏，保证任何环境都能操作窗口。
	u.winHint = widget.NewLabel("")
	u.winHint.Wrapping = fyne.TextWrapWord
	winBtns := container.NewHBox(
		widget.NewButton("最小化", func() { u.windowAction("minimize") }),
		widget.NewButton("最大化 / 还原", func() { u.windowAction("maximize") }),
	)
	u.trayBtn = widget.NewButton("收进托盘", func() {
		if u.win != nil {
			u.win.Hide()
		}
	})
	winBar := container.NewHBox(u.winHint, layout.NewSpacer(), winBtns, u.trayBtn)

	// 探测要等窗口被 WM 接管（_NET_WM_ALLOWED_ACTIONS 才会出现），所以放到后台
	// 重试几次；连 X11 也可能阻塞，绝不能在 build/界面线程里做。
	go func() {
		for i := 0; i < 5; i++ {
			time.Sleep(800 * time.Millisecond)
			if !systemWindowControls() {
				continue
			}
			// 系统标题栏已经有最小化 / 最大化：撤掉自绘按钮，
			// 托盘入口只在托盘真的可用时保留，否则整条收起来。
			fyne.Do(func() {
				if u.trayBtn == nil || u.trayBtn.Disabled() {
					winBar.Hide()
					return
				}
				winBtns.Hide()
			})
			return
		}
		// 系统标题栏没有这些按钮：保留自绘栏，但要先确认 X11 真的能操作窗口。
		if !windowControlsSupported() {
			fyne.Do(func() {
				winBtns.Hide()
				u.winHint.SetText("当前会话无法控制窗口大小，请使用系统标题栏。")
			})
		}
	}()

	return container.NewBorder(winBar, nil, nil, nil, u.tabs)
}

// windowAction 执行窗口控制动作，失败时在控制条上给出原因。
func (u *ui) windowAction(kind string) {
	var err error
	switch kind {
	case "minimize":
		err = windowMinimize()
	case "maximize":
		err = windowToggleMaximize()
	}
	if err != nil && u.winHint != nil {
		u.winHint.SetText(err.Error())
		return
	}
	if u.winHint != nil && windowControlsSupported() {
		u.winHint.SetText("")
	}
}

// tryRecover 扫描本机监听端口，找出实际在跑的 mugshot-server 并把连接地址改回它。
// force=false 时带 20 秒冷却，避免离线期间反复扫描。
func (u *ui) tryRecover(force bool) {
	if !u.recoverBusy.CompareAndSwap(false, true) {
		return
	}
	defer u.recoverBusy.Store(false)

	if !force {
		u.recoverMu.Lock()
		if time.Since(u.lastRecover) < 20*time.Second {
			u.recoverMu.Unlock()
			return
		}
		u.lastRecover = time.Now()
		u.recoverMu.Unlock()
	}

	found := discoverServerURL()
	if found == "" || found == u.serverURL() {
		if force {
			fyne.Do(func() {
				u.svcResult.SetText("没有在本机找到正在运行的 mugshot-server（已扫描全部监听端口）")
			})
		}
		return
	}
	fyne.Do(func() {
		old := u.serverURL()
		u.setServerURL(found)
		u.svcResult.SetText(fmt.Sprintf("服务端实际监听在 %s（原先填的是 %s），已自动改回连接地址；如需换端口请到\"设置\"页重新保存。", found, old))
	})
}

// selectTab 切换到指定标签页（界面线程调用）。
func (u *ui) selectTab(name string) {
	if u.tabs == nil {
		return
	}
	for _, it := range u.tabs.Items {
		if it.Text == name {
			u.tabs.Select(it)
			return
		}
	}
}

// 轮询节奏：在线时保持较快的刷新（2s 状态 / 3s 设备），
// 离线时放慢到 6s 且跳过设备轮询，避免服务不可达时每 2 秒一次的无谓请求。
const (
	healthOnlineInterval  = 2 * time.Second
	healthOfflineInterval = 6 * time.Second
	deviceOnlineInterval  = 3 * time.Second
	deviceOfflineInterval = 6 * time.Second
	// 运行日志自动刷新间隔：仅当日志页可见时生效，5 秒拉取一次最新 journal。
	logAutoInterval = 5 * time.Second
	// 服务状态（systemctl is-active）后台采集间隔，供界面读缓存。
	serviceStateInterval = 6 * time.Second
)

func (u *ui) startPolling() {
	go u.healthLoop()
	go u.deviceLoop()
	go u.logLoop()
	go u.serviceStateLoop()
	// 启动即加载一次日志，避免首访运行日志页时空白或需手动点击。
	u.refreshRunLog()
}

// serviceStateLoop 后台定时采集 systemctl 状态，界面只读缓存，
// 避免 systemctl 的 3 秒超时把界面线程卡住。
func (u *ui) serviceStateLoop() {
	refreshServiceStateCache()
	for {
		select {
		case <-u.quit:
			return
		case <-time.After(serviceStateInterval):
			refreshServiceStateCache()
		}
	}
}

func (u *ui) healthLoop() {
	for {
		u.refreshHealth()
		d := healthOnlineInterval
		if !u.online.Load() {
			d = healthOfflineInterval
		}
		select {
		case <-u.quit:
			return
		case <-time.After(d):
		}
	}
}

func (u *ui) deviceLoop() {
	for {
		if u.online.Load() {
			u.refreshDevices()
		}
		d := deviceOnlineInterval
		if !u.online.Load() {
			d = deviceOfflineInterval
		}
		select {
		case <-u.quit:
			return
		case <-time.After(d):
		}
	}
}

// logLoop 每 5 秒自动刷新一次运行日志，但仅在日志页为当前活动标签时执行，
// 避免用户在其他标签页时无谓调用 journalctl 造成卡顿。
func (u *ui) logLoop() {
	for {
		select {
		case <-u.quit:
			return
		case <-time.After(logAutoInterval):
		}
		if u.logTabActive.Load() {
			u.refreshRunLog()
		}
	}
}

func (u *ui) refreshHealth() {
	cli := u.client()
	data, err := cli.get("/health", false)
	if err != nil {
		u.online.Store(false)
		// 本机服务端"连不上"多半是端口对不上：自动找出它实际监听的端口并改回
		if u.serverURLIsLocal() && serverInstalled() {
			u.tryRecover(false)
		}
		tx := fmt.Sprintf("无法连接 %s（%v）", cli.base, err)
		// 内容不变就不排队到界面线程，离线时每 2 秒一次的重绘会拖慢点击响应
		u.mu.Lock()
		same := tx == u.lastStatusTx
		if !same {
			u.lastStatusTx = tx
		}
		u.mu.Unlock()
		if same {
			return
		}
		fyne.Do(func() {
			u.setDot(false)
			u.statusLn.SetText(tx)
			// 只有连本机才可能是"没装服务端"，远程地址连不上不该引导安装
			u.showInstallOffer(u.serverURLIsLocal())
		})
		return
	}
	// 服务已可达即视为在线；离线→在线切换时立即刷新一次设备列表
	regained := !u.online.Swap(true)
	var h healthResp
	if json.Unmarshal(data, &h) != nil || !h.OK {
		if regained {
			go u.refreshDevices()
		}
		return
	}
	tx := fmt.Sprintf("版本 %s · 已运行 %s · 在线设备 %d / %d",
		h.Version, fmtUptime(h.UptimeSec), h.DevicesOnline, h.DevicesTotal)
	// lastStatusTx 会被轮询线程和更新后的界面线程同时写入，比较与写入都要加锁
	u.mu.Lock()
	same := tx == u.lastStatusTx
	if !same {
		u.lastStatusTx = tx
	}
	u.mu.Unlock()
	if same {
		if regained {
			go u.refreshDevices()
		}
		return
	}
	fyne.Do(func() {
		u.setDot(true)
		u.statusLn.SetText(tx)
		u.showInstallOffer(false)
	})
	if regained {
		go u.refreshDevices()
	}
}

func (u *ui) refreshDevices() {
	cli := u.client()
	// 管理端需要看到被"移除"的设备才能恢复，因此带上 include_hidden=1
	data, err := cli.get("/devices?include_hidden=1", true)
	if err != nil {
		return
	}
	var d devicesResp
	if json.Unmarshal(data, &d) != nil || !d.OK {
		return
	}
	rows := d.Devices
	// 数据无变化时跳过整块重绘
	sig := deviceSig(rows)
	u.mu.Lock()
	same := sig == u.lastDevSig
	if !same {
		u.lastDevSig = sig
	}
	u.mu.Unlock()
	if same {
		return
	}
	fyne.Do(func() {
		visible, hidden := 0, 0
		for _, r := range rows {
			if r.Hidden {
				hidden++
				continue
			}
			visible++
		}
		switch {
		case len(rows) == 0:
			u.devSummary.SetText("暂无设备：在手机上安装上报端 App，填入本机地址与 Token 后会自动出现在这里。")
		case hidden > 0:
			u.devSummary.SetText(fmt.Sprintf("共 %d 台设备（另有 %d 台已从列表移除）", visible, hidden))
		default:
			u.devSummary.SetText(fmt.Sprintf("共 %d 台设备", visible))
		}
		u.devList.Objects = nil
		for _, r := range rows {
			u.devList.Add(u.deviceRowWidget(r))
		}
		u.devList.Refresh()
	})
}

// deviceRowWidget 渲染一行设备：状态点、名称、上报概况，以及移除/删除操作。
func (u *ui) deviceRowWidget(r deviceRow) fyne.CanvasObject {
	name := r.DeviceName
	if r.Model != "" {
		name += "（" + r.Model + "）"
	}
	info := fmt.Sprintf("%s · 最近上报 %s · 累计 %d 次", name, relTime(r.LastReportAt), r.ReportCount)
	if watch := r.LastReport.Payload.Watch; watch.Connected {
		wn := watch.Name
		if wn == "" {
			wn = "已连接"
		}
		info += " · 手表 " + wn
	} else {
		info += " · 手表未绑定"
	}
	if r.Hidden {
		info += " · 已从列表移除"
	}
	line := widget.NewRichText(
		&widget.TextSegment{Text: "● ", Style: dotStyle(r.Online)},
		&widget.TextSegment{Text: info, Style: widget.RichTextStyle{Inline: true}},
	)
	line.Wrapping = fyne.TextWrapWord

	if r.Hidden {
		restore := widget.NewButton("恢复", func() { u.deviceAction(r, "unhide") })
		return container.NewBorder(nil, nil, nil, restore, line)
	}
	hr := widget.NewButton("心率", func() { u.measureDevice(r, "heart_rate", "心率") })
	bp := widget.NewButton("血压", func() { u.measureDevice(r, "blood_pressure", "血压") })
	spo := widget.NewButton("血氧", func() { u.measureDevice(r, "spo2", "血氧") })
	// 未绑定/未连接手表时禁用心率/血压/血氧测量
	if !r.LastReport.Payload.Watch.Connected {
		hr.Disable()
		bp.Disable()
		spo.Disable()
	}
	remove := widget.NewButton("移除", func() { u.confirmDeviceAction(r, "hide") })
	del := widget.NewButton("删除", func() { u.confirmDeviceAction(r, "delete") })
	ops := container.NewHBox(hr, bp, spo, remove, del)
	return container.NewBorder(nil, nil, nil, ops, line)
}

// confirmDeviceAction 二次确认后执行设备管理操作。
func (u *ui) confirmDeviceAction(r deviceRow, action string) {
	var title, msg string
	switch action {
	case "hide":
		title = "从列表移除"
		msg = fmt.Sprintf("将把「%s」从设备列表移除，历史数据保留；\n该设备下次上报时会重新出现。\n确定继续？", r.DeviceName)
	case "delete":
		title = "彻底删除设备"
		msg = fmt.Sprintf("将彻底删除「%s」及其全部历史数据，无法恢复。\n确定继续？", r.DeviceName)
	}
	dialog.NewConfirm(title, msg, func(ok bool) {
		if ok {
			go u.deviceAction(r, action)
		}
	}, u.win).Show()
}

// deviceAction 调用服务端 POST /devices 执行移除/恢复/删除。
func (u *ui) deviceAction(r deviceRow, action string) {
	cli := u.client()
	body := map[string]string{"device": r.DeviceID, "action": action}
	if _, err := cli.postJSON("/devices", body); err != nil {
		fyne.Do(func() {
			if u.devResult != nil {
				u.devResult.SetText(fmt.Sprintf("设备操作失败：%v", err))
			}
		})
		return
	}
	fyne.Do(func() {
		if u.devResult != nil {
			u.devResult.SetText("")
		}
	})
	u.refreshDevices()
}

// measureDevice 下发手表测量命令（心率/血压/血氧），等设备测完上报后弹出读数结果。
func (u *ui) measureDevice(r deviceRow, kind, label string) {
	cli := u.client()
	go func() {
		fyne.Do(func() {
			if u.devResult != nil {
				u.devResult.SetText("正在让「" + r.DeviceName + "」的手表测量" + label + "…")
			}
		})
		body := map[string]any{"device": r.DeviceID, "measure": kind, "timeout_ms": 130000}
		data, err := cli.postMeasure("/measure", body, 140*time.Second)
		var mr measureResp
		if err == nil {
			_ = json.Unmarshal(data, &mr)
		}
		fyne.Do(func() {
			if err != nil {
				if u.devResult != nil {
					u.devResult.SetText("测量失败：" + err.Error())
				}
				dialog.NewError(fmt.Errorf("测量失败：%v", err), u.win).Show()
				return
			}
			w := mr.Device.LastReport.Payload.Watch
			if w.HeartRate == 0 && w.Spo2 == 0 && w.BP == "" {
				w = mr.Report.Payload.Watch
			}
			var lines []string
			if !w.Connected {
				lines = append(lines, "手表未连接，未取得本次测量读数。")
			} else {
				name := w.Name
				if name == "" {
					name = "已连接"
				}
				lines = append(lines, "手表："+name)
				if w.HeartRate > 0 {
					lines = append(lines, fmt.Sprintf("心率：%d bpm", w.HeartRate))
				}
				if w.BP != "" {
					lines = append(lines, "血压："+w.BP)
				}
				if w.Spo2 > 0 {
					lines = append(lines, fmt.Sprintf("血氧：%d%%", w.Spo2))
				}
			}
			if !mr.OK {
				reason := mr.Error
				if reason == "" {
					reason = mr.Note
				}
				lines = append(lines, "结果："+reason)
			} else {
				lines = append(lines, "数据来源："+mr.DataSource)
			}
			text := strings.Join(lines, "\n")
			if u.devResult != nil {
				u.devResult.SetText(text)
			}
			dialog.NewInformation("测量结果 · "+r.DeviceName+"（"+label+"）", text, u.win).Show()
		})
		u.refreshDevices()
	}()
}

func deviceSig(rows []deviceRow) string {
	var b strings.Builder
	fmt.Fprintf(&b, "n=%d;", len(rows))
	// 分钟粒度：设备每次上报（秒级）都会变的数据不触发整块重绘，低端软件渲染设备扛不住
	for _, r := range rows {
		fmt.Fprintf(&b, "%s|%s|%t|%t|%d;", r.DeviceID, r.DeviceName, r.Online, r.Hidden, r.LastReportAt/60000)
	}
	return b.String()
}

// checkUpdate 在后台线程查询版本，避免同步 HTTP 阻塞界面线程
// （无 GPU 设备上界面线程一旦被网络请求占住，按钮点击会明显卡顿）。
func (u *ui) checkUpdate() {
	u.verLabel.SetText("正在检查更新……")
	cli := u.client()
	go func() {
		data, err := cli.get("/version", false)
		if err != nil {
			fyne.Do(func() { u.verLabel.SetText("检查失败：" + err.Error()) })
			return
		}
		var v versionResp
		if json.Unmarshal(data, &v) != nil {
			fyne.Do(func() { u.verLabel.SetText("检查失败：响应格式异常") })
			return
		}
		fyne.Do(func() {
			if v.Update {
				u.verLabel.SetText(fmt.Sprintf("当前 %s，最新发布 %s，点击\"手动更新服务端\"升级", v.Version, v.Latest))
			} else {
				u.verLabel.SetText(fmt.Sprintf("当前 %s 已是最新", v.Version))
			}
		})
	}()
}

// doUpdate 走服务端 POST /admin/update 自更新链路：
// 服务端后台下载新版本替换自身二进制后退出，systemd Restart=always 拉起新版本。
// deb 安装（/usr 只读）时服务端会直接返回"无法自更新"，这里自动改用 deb 升级，
// 不再像以前那样先回"正在更新"再在后台失败、界面还误报成功。
func (u *ui) doUpdate() {
	cli := u.client()
	fyne.Do(func() { u.verLabel.SetText("正在检查更新……") })

	// 先看服务端是否自认为已是最新：已经最新就别再折腾一遍
	if v, err := u.fetchVersion(cli); err == nil && v.Latest != "" && !v.Update {
		fyne.Do(func() {
			u.verLabel.SetText("服务端已是最新（" + v.Latest + "，当前构建 " + v.Version + "）")
		})
		return
	}

	// deb 安装（/usr/bin）直接走 deb 升级：/usr 只读时自更新必然失败，
	// 而且旧服务端的自更新逻辑不可靠（可能把镜像里的旧二进制换上去）
	if u.serverURLIsLocal() && serverInstallKind() == "deb" {
		fyne.Do(func() { u.verLabel.SetText("deb 安装方式，改用 deb 升级……") })
		u.upgradeByDeb()
		return
	}

	fyne.Do(func() { u.verLabel.SetText("正在请求更新……") })
	data, err := cli.postSlow("/admin/update", 10*time.Minute)
	if err != nil {
		msg := err.Error()
		if strings.Contains(msg, "自更新") || strings.Contains(msg, "不可写") || strings.Contains(msg, "无法自更新") {
			fyne.Do(func() { u.verLabel.SetText("自更新不可用（" + msg + "），改用 deb 升级……") })
			u.upgradeByDeb()
			return
		}
		fyne.Do(func() { u.verLabel.SetText("更新请求失败：" + msg) })
		return
	}
	var resp struct {
		OK      bool   `json:"ok"`
		Updated bool   `json:"updated"`
		Current string `json:"current"`
		Note    string `json:"note"`
	}
	if json.Unmarshal(data, &resp) != nil || !resp.OK {
		note := resp.Note
		if note == "" {
			note = "响应格式异常"
		}
		fyne.Do(func() { u.verLabel.SetText("更新失败：" + note) })
		return
	}
	if !resp.Updated {
		fyne.Do(func() { u.verLabel.SetText(resp.Note) })
		return
	}
	fyne.Do(func() { u.verLabel.SetText("服务端正在后台下载新版本并重启，请稍候……") })

	// 成功判据不是"版本号变了"，而是服务端自己确认"已是最新"：
	// 旧服务端可能把镜像里的旧二进制换上去，版本号变了但其实没升到最新
	for i := 0; i < 20; i++ {
		time.Sleep(2 * time.Second)
		v, err := u.fetchVersion(cli)
		if err != nil || v.Latest == "" {
			continue
		}
		if !v.Update {
			latest, cur := v.Latest, v.Version
			fyne.Do(func() {
				u.verLabel.SetText(fmt.Sprintf("更新完成，服务端已是最新（%s，当前构建 %s）", latest, cur))
				u.refreshHealth()
			})
			return
		}
		if i >= 4 {
			break
		}
	}
	fyne.Do(func() {
		u.verLabel.SetText("自更新没有升到最新（服务端仍提示有新版本），改用 deb 升级……")
	})
	u.upgradeByDeb()
}

// fetchVersion 读取 /version：服务端当前构建、最新发布、是否还有更新。
func (u *ui) fetchVersion(cli *client) (versionResp, error) {
	data, err := cli.get("/version", false)
	if err != nil {
		return versionResp{}, err
	}
	var v versionResp
	if err := json.Unmarshal(data, &v); err != nil {
		return versionResp{}, err
	}
	return v, nil
}

// 三种日志视图的说明文案。
const (
	logHintRestart = "只看本次运行：显示服务本次运行以来的日志（来自服务端接口，不需要任何系统权限）；本页可见时每 5 秒自动刷新最新内容。"
	logHint24h     = "最近 24 小时：跨重启查看历史日志（需要 journal 读取权限；没有时自动退回本次运行日志并说明）。"
	logHintInstall = "一键安装日志：记录「一键安装 / deb 升级服务端」每一步的输出；点其他按钮可切回服务日志。"
)

// setLogMode 切换日志视图并同步按钮与说明文案（界面线程调用）。
func (u *ui) setLogMode(mode string) {
	u.logMode = mode
	switch mode {
	case logMode24h:
		u.logHint.SetText(logHint24h)
		u.logModeBtn.SetText("只看本次运行")
		u.installLogBtn.SetText("查看安装日志")
	case logModeInstall:
		u.logHint.SetText(logHintInstall)
		u.logModeBtn.SetText("只看本次运行")
		u.installLogBtn.SetText("正在查看安装日志")
	default:
		u.logHint.SetText(logHintRestart)
		u.logModeBtn.SetText("查看最近 24 小时")
		u.installLogBtn.SetText("查看安装日志")
	}
}

// appendInstallLog 追加一行安装日志，并切到"运行日志"页的安装视图展示。
func (u *ui) appendInstallLog(line string) {
	stamped := time.Now().Format("15:04:05") + "  " + line
	u.installLogMu.Lock()
	if u.installLogText == "" {
		u.installLogText = stamped
	} else {
		u.installLogText += "\n" + stamped
	}
	text := u.installLogText
	u.installLogMu.Unlock()
	fyne.Do(func() { u.applyInstallLog(text) })
}

// applyInstallLog 显示安装日志内容并跳到运行日志页（界面线程调用）。
func (u *ui) applyInstallLog(text string) {
	// 先切视图再选标签：OnSelected 会触发 refreshRunLog，安装视图下它会直接返回
	u.setLogMode(logModeInstall)
	u.applyRunLog(text)
	u.selectTab(tabRunLog)
}

// showInstallLogView 手动切到安装日志视图。
func (u *ui) showInstallLogView() {
	u.installLogMu.Lock()
	text := u.installLogText
	u.installLogMu.Unlock()
	if strings.TrimSpace(text) == "" {
		text = "尚未执行过「一键安装本机服务端」"
	}
	u.applyInstallLog(text)
}

// toggleLogMode 在"只看本次运行"与"最近 24 小时"两种视图间切换。
func (u *ui) toggleLogMode() {
	if u.logMode == logModeRestart {
		u.setLogMode(logMode24h)
	} else {
		u.setLogMode(logModeRestart)
	}
	u.setLogText("")
	u.refreshRunLog()
}

// refreshRunLog 重新加载服务日志（journalctl）。
// 同一时刻只允许一次读取在进行（logBusy），自动刷新撞上手动刷新时直接跳过，
// 避免多次 journalctl 叠加拖慢界面。
func (u *ui) refreshRunLog() {
	// 安装视图展示的是本地安装过程，不读 journalctl
	if u.logMode == logModeInstall {
		return
	}
	if !u.logBusy.CompareAndSwap(false, true) {
		return
	}
	mode := u.logMode
	// 仅首次加载/切换视图时显示占位；自动刷新不再先把内容清空，
	// 否则每 5 秒闪一次“正在加载日志……”。
	if u.loadLogText() == "" {
		u.logView.SetText("正在加载日志……")
	}
	go func() {
		defer u.logBusy.Store(false)
		text, err := u.fetchRunLog(mode)
		state := serviceState()
		fyne.Do(func() {
			if err != nil {
				text = "读取日志失败：" + err.Error() +
					"\n\n提示：日志来自服务端接口（服务未启动时读不到）；" +
					"跨重启历史需要 journal 权限：sudo usermod -aG systemd-journal $USER 后注销重登。"
			} else if logLooksEmpty(text) {
				text = "没有读到日志。\n\n可能原因：\n" +
					"1. 服务未启动或本次运行还没产生日志（可在概览页点\"启动服务\"）\n" +
					"2. 服务端版本过旧（v1.2.26 之前没有日志接口），请先升级服务端\n\n" +
					"也可以切换到\"查看最近 24 小时\"。"
			}
			// 服务没在跑时把状态摆在最前面，避免"日志为空"让人一头雾水
			if state != "" && state != "active" {
				text = "⚠ 服务当前未在运行（systemctl is-active = " + state + "）\n\n" + text
			}
			u.applyRunLog(text)
		})
	}()
}

func (u *ui) loadLogText() string {
	u.logMu.Lock()
	defer u.logMu.Unlock()
	return u.logText
}

func (u *ui) setLogText(t string) {
	u.logMu.Lock()
	u.logText = t
	u.logMu.Unlock()
}

// applyRunLog 增量应用日志文本：内容未变化时直接跳过，避免无谓重绘；
// 内容变化时保持滚动位置，原本停在底部则跟随到最新一行。
func (u *ui) applyRunLog(text string) {
	if text == u.loadLogText() {
		return
	}
	s := u.logScroll
	atBottom := true
	prev := fyne.NewPos(0, 0)
	if s != nil {
		prev = s.Offset
		maxY := s.Content.MinSize().Height - s.Size().Height
		if maxY < 0 {
			maxY = 0
		}
		atBottom = maxY-prev.Y <= 8
	}
	u.setLogText(text)
	u.logView.SetText(text)
	if s == nil {
		return
	}
	if atBottom {
		s.ScrollToBottom()
		return
	}
	maxY := s.Content.MinSize().Height - s.Size().Height
	if maxY < 0 {
		maxY = 0
	}
	if prev.Y > maxY {
		prev.Y = maxY
	}
	s.Offset = prev
}

// serviceStartSince 返回服务最近一次启动的时间字符串（供 journalctl --since）。
func serviceStartSince() (string, bool) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "systemctl", "show", "-p", "ActiveEnterTimestamp", "--value", "mugshot-server").Output()
	s := strings.TrimSpace(string(out))
	if err != nil || s == "" || s == "n/a" {
		return "", false
	}
	return s, true
}

// maxLogLines 日志页最多加载的行数。Fyne 多行文本控件渲染上千行在
// 无 GPU（软件渲染）设备上会造成明显卡顿，超长日志请用 journalctl 查看。
const maxLogLines = 500

// logLooksEmpty 判断读到的日志是否"什么都没有"。
func logLooksEmpty(s string) bool {
	t := strings.TrimSpace(s)
	return t == "" || strings.Contains(t, "-- No entries --")
}

// apiLogs 通过服务端接口读取运行日志：不需要任何系统权限，服务在跑就一定能读到。
func (u *ui) apiLogs(lines int) (string, error) {
	data, err := u.client().get("/admin/logs?lines="+strconv.Itoa(lines), true)
	if err != nil {
		return "", err
	}
	var resp struct {
		OK   bool   `json:"ok"`
		Logs string `json:"logs"`
	}
	if json.Unmarshal(data, &resp) != nil || !resp.OK {
		return "", errors.New("日志接口响应格式异常")
	}
	return resp.Logs, nil
}

// journalLogs 直接读 journal（用户在 systemd-journal/adm 组内或 root 才读得到）。
// 这里绝不调用 pkexec：日志页每 5 秒自动刷新，反复弹管理员密码窗口没法用。
// mode = "restart" 只取服务最近一次启动之后的日志；"24h" 取最近 24 小时。
func journalLogs(mode string) (string, error) {
	args := []string{"-u", "mugshot-server", "--no-pager", "-n", fmt.Sprint(maxLogLines)}
	if mode == logModeRestart {
		since, ok := serviceStartSince()
		if !ok {
			return "", errors.New("无法获取服务启动时间（服务可能未启动，或 systemctl 不可用）")
		}
		args = append(args, "--since", since)
	} else {
		args = append(args, "--since", "-24 hours")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "journalctl", args...).Output()
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// fetchRunLog 依次尝试：服务端日志接口（免权限）→ journalctl 直接读（免授权）。
// 全程不弹管理员密码窗口。
func (u *ui) fetchRunLog(mode string) (string, error) {
	apiText, apiErr := u.apiLogs(maxLogLines)
	apiOK := apiErr == nil && !logLooksEmpty(apiText)

	if mode == logMode24h {
		// 跨重启历史只有 journal 才有；没权限时退回服务端本次运行日志并说明
		if jt, err := journalLogs(mode); err == nil && !logLooksEmpty(jt) {
			return jt, nil
		}
		if apiOK {
			return apiText + "\n\n（当前用户没有 journal 读取权限，" +
				"「最近 24 小时」只显示服务本次运行的日志；" +
				"执行 sudo usermod -aG systemd-journal $USER 并注销重登后可看完整历史）", nil
		}
	}
	if apiOK {
		return apiText, nil
	}
	if jt, err := journalLogs(mode); err == nil && !logLooksEmpty(jt) {
		return jt, nil
	}
	if apiErr != nil {
		return "", apiErr
	}
	return apiText, nil
}

func fmtUptime(sec int64) string {
	d := sec / 86400
	h := sec % 86400 / 3600
	m := sec % 3600 / 60
	switch {
	case d > 0:
		return fmt.Sprintf("%d天%d小时", d, h)
	case h > 0:
		return fmt.Sprintf("%d小时%d分", h, m)
	default:
		return fmt.Sprintf("%d分钟", m)
	}
}

func relTime(ms int64) string {
	if ms <= 0 {
		return "从未"
	}
	d := time.Duration(time.Now().UnixMilli()-ms) * time.Millisecond
	switch {
	case d < time.Minute:
		return "刚刚"
	case d < time.Hour:
		return fmt.Sprintf("%d 分钟前", int(d.Minutes()))
	case d < 24*time.Hour:
		return fmt.Sprintf("%d 小时前", int(d.Hours()))
	default:
		return fmt.Sprintf("%d 天前", int(d.Hours()/24))
	}
}
