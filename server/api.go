package main

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

// API exposes the HTTP surface used by the Mugshot Yunzai plugin (and health
// probes / CLI tooling). All plugin-facing endpoints require the plugin
// token; the HTTP report ingest requires the device token.
type API struct {
	cfg   *Config
	store *Store
	hub   *Hub

	// relisten 用于运行期切换监听端口（设置页改监听地址时热生效）。
	// 为 nil 时只改配置不换端口（单元测试场景）。
	relisten func(string) error
}

func NewAPI(cfg *Config, store *Store, hub *Hub) *API {
	return &API{cfg: cfg, store: store, hub: hub}
}

// SetRelisten 注入端口热切换回调。
func (a *API) SetRelisten(fn func(string) error) {
	a.relisten = fn
}

func (a *API) Register(mux *http.ServeMux) {
	mux.HandleFunc("/health", a.handleHealth)
	mux.HandleFunc("/version", a.handleVersion)
	mux.HandleFunc("/devices", a.requirePlugin(a.handleDevices))
	mux.HandleFunc("/status", a.requirePlugin(a.handleStatus))
	mux.HandleFunc("/measure", a.requirePlugin(a.handleMeasure))
	mux.HandleFunc("/admin/update_check", a.requirePlugin(a.handleUpdateCheck))
	mux.HandleFunc("/admin/update", a.requirePlugin(a.handleUpdate))
	mux.HandleFunc("/admin/config", a.requirePlugin(a.handleAdminConfig))
	mux.HandleFunc("/admin/logs", a.requirePlugin(a.handleAdminLogs))
	mux.HandleFunc("/admin/restart", a.requirePlugin(a.handleRestart))
	mux.HandleFunc("/local/config", a.handleLocalConfig)
	mux.HandleFunc("/api/v1/report", a.requireDevice(a.handleHTTPReport))
}

// ---- auth ----

func bearerToken(r *http.Request) string {
	const prefix = "Bearer "
	auth := r.Header.Get("Authorization")
	if len(auth) > len(prefix) && auth[:len(prefix)] == prefix {
		return auth[len(prefix):]
	}
	return r.URL.Query().Get("token")
}

func tokenEqual(got, want string) bool {
	if want == "" || got == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(got), []byte(want)) == 1
}

// deviceTokenValid 判断请求令牌是否有效：统一 token 或旧 device_token 都接受。
func deviceTokenValid(cfg *Config, got string) bool {
	return cfg.DeviceTokenValid(got)
}

// pluginTokenValid 判断请求令牌是否有效：统一 token 或旧 plugin_token 都接受。
func pluginTokenValid(cfg *Config, got string) bool {
	return cfg.PluginTokenValid(got)
}

// pluginAuth 判断请求方是否持有有效令牌。token 是统一令牌；
// device_token / plugin_token 是旧配置里的字段，迁移期间继续接受。
func (a *API) pluginAuth(got string) bool {
	return pluginTokenValid(a.cfg, got)
}

func (a *API) deviceAuth(got string) bool {
	return deviceTokenValid(a.cfg, got)
}

func (a *API) requirePlugin(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !a.pluginAuth(bearerToken(r)) {
			a.logAuthFail("插件", r)
			writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "unauthorized"})
			return
		}
		next(w, r)
	}
}

func (a *API) requireDevice(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !a.deviceAuth(bearerToken(r)) {
			a.logAuthFail("设备", r)
			writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "unauthorized"})
			return
		}
		next(w, r)
	}
}

// logAuthFail 记录鉴权失败。客户端用错 Token 时会持续重试，
// 不做限流会每几秒刷一条把 journal 冲垮：同一 IP+路径每分钟只记一条，
// 并带上这段时间内的失败次数。
func (a *API) logAuthFail(kind string, r *http.Request) {
	ip := remoteIP(r)
	key := kind + "|" + ip + "|" + r.URL.Path
	if ok, count := authFailLog.shouldLog(key); ok {
		if count > 1 {
			log.Printf("[api] %s鉴权失败 ip=%s path=%s（过去一分钟失败 %d 次，Token 不匹配）", kind, ip, r.URL.Path, count)
		} else {
			log.Printf("[api] %s鉴权失败 ip=%s path=%s（Token 不匹配）", kind, ip, r.URL.Path)
		}
	}
}

// remoteIP 解析请求的远端 IP。
//
// 直连 peer 为回环地址（127.0.0.1 / ::1）时，认为本服务被本机反向代理
// （nginx / caddy）以回环转发，此时从 X-Forwarded-For 取最左端（原始客户端）
// IP；直连 peer 为回环以外的地址时**不信任** X-Forwarded-For，直接返回 peer
// 地址——否则公网客户端可伪造该头让 remoteIP 返回任意值，绕过
// handleLocalConfig 的"仅回环可读 Token"限制。
func remoteIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		// SplitHostPort 对无端口的裸 IP 会报错；此时 RemoteAddr 本身即 host
		host = r.RemoteAddr
	}
	if !isLoopbackHost(host) {
		return host
	}
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		parts := strings.Split(xff, ",")
		for _, p := range parts {
			candidate := strings.TrimSpace(p)
			if candidate != "" {
				return candidate
			}
		}
	}
	return host
}

// isLoopbackHost 判断 host 是否为回环地址（127.0.0.1 / ::1 / 127.x 等）。
// IPv6 的 r.RemoteAddr 形如 "[::1]:41000"，SplitHostPort 已剥离为 "::1"，可正常解析。
func isLoopbackHost(host string) bool {
	if host == "" {
		return false
	}
	if ip := net.ParseIP(host); ip != nil {
		return ip.IsLoopback()
	}
	return false
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

// ---- handlers ----

func (a *API) handleHealth(w http.ResponseWriter, r *http.Request) {
	views := a.store.ListDevices()
	online := 0
	a.hub.FillOnline(views)
	for _, v := range views {
		if v.Online {
			online++
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":             true,
		"name":           "mugshot-server",
		"version":        version,
		"release":        releaseTag,
		"commit":         commit,
		"go":             goVersion(),
		"uptime_sec":     uptimeSec(),
		"devices_total":  len(views),
		"devices_online": online,
		"server_time":    nowMs(),
	})
}

func (a *API) handleVersion(w http.ResponseWriter, r *http.Request) {
	rel, err := CheckLatestRelease(a.cfg)
	latest := ""
	if err == nil {
		latest = rel.Tag
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":        "mugshot-server",
		"version":     version,
		"release":     releaseTag,
		"commit":      commit,
		"go":          goVersion(),
		"latest":      latest,
		"update":      latest != "" && NewerThan(latest, releaseTag),
		"server_time": nowMs(),
	})
}

// handleLocalConfig 给同机运行的 GUI 免授权读取统一 Token。
// 仅接受本机回环来源，局域网/远程请求一律拒绝，避免 Token 泄露到网内其他主机。
func (a *API) handleLocalConfig(w http.ResponseWriter, r *http.Request) {
	host := remoteIP(r)
	if host != "127.0.0.1" && host != "::1" {
		writeJSON(w, http.StatusForbidden, map[string]any{"ok": false, "error": "local only"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":     true,
		"token":  a.cfg.GetToken(),
		"listen": a.cfg.GetListen(),
	})
}

// adminConfigSettings 是 GET /admin/config 返回给 GUI / 管理端 App 的服务端设置视图。
type adminConfigSettings struct {
	OK               bool   `json:"ok"`
	Listen           string `json:"listen"`
	Token            string `json:"token"`
	DataDir          string `json:"data_dir"`
	ReportRatePerMin int    `json:"report_rate_per_min"`
	FreshTimeoutMs   int    `json:"fresh_timeout_ms"`
	FreshCooldownMs  int    `json:"fresh_cooldown_ms"`
	RetentionDays    int    `json:"retention_days"`
	OnlineTimeoutSec int    `json:"online_timeout_sec"`
	GithubRepo       string `json:"github_repo"`
	GithubMirror     string `json:"github_mirror"`
	UpdateAutoCheck  bool   `json:"update_auto_check"`
	UpdateAutoApply  bool   `json:"update_auto_apply"`
	WebUIEnabled     bool   `json:"webui_enabled"`
}

func (a *API) handleAdminConfig(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, adminConfigSettings{
			OK:               true,
			Listen:           a.cfg.GetListen(),
			Token:            a.cfg.GetToken(),
			DataDir:          a.cfg.GetDataDir(),
			ReportRatePerMin: a.cfg.GetReportRatePerMin(),
			FreshTimeoutMs:   a.cfg.GetFreshTimeoutMs(),
			FreshCooldownMs:  a.cfg.GetFreshCooldownMs(),
			RetentionDays:    a.cfg.GetRetentionDays(),
			OnlineTimeoutSec: a.cfg.GetOnlineTimeoutSec(),
			GithubRepo:       a.cfg.GetGithubRepo(),
			GithubMirror:     a.cfg.GetGithubMirror(),
			UpdateAutoCheck:  a.cfg.GetUpdateAutoCheck(),
			UpdateAutoApply:  a.cfg.GetUpdateAutoApply(),
			WebUIEnabled:     a.cfg.GetWebUIEnabled(),
		})
	case http.MethodPost:
		a.handleSetConfig(w, r)
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
	}
}

// handleRestart 重启服务：回包后进程退出，由 systemd Restart=always 拉起。
// 非 systemd 环境（手动运行、无重启策略的容器）不会自动拉起，响应里会说明。
func (a *API) handleRestart(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":   true,
		"note": "服务即将重启（约几秒后恢复）；由 systemd Restart=always 自动拉起，手动运行的环境需要自己重新启动",
	})
	go func() {
		time.Sleep(500 * time.Millisecond) // let the response flush
		log.Printf("[api] 收到重启请求 ip=%s，退出进程等待 systemd 拉起", remoteIP(r))
		a.hub.Close()
		a.store.Close()
		osExit(0)
	}()
}

// handleAdminLogs 返回服务本次运行以来的日志（内存环形缓冲，最多 2000 行）。
// 供管理端 App 查看运行日志；不依赖 journalctl 权限，容器环境同样可用。
func (a *API) handleAdminLogs(w http.ResponseWriter, r *http.Request) {
	lines := 500
	if v := r.URL.Query().Get("lines"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 && n <= 2000 {
			lines = n
		}
	}
	buf := logBuffer.Lines(lines)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":         true,
		"lines":      len(buf),
		"logs":       strings.Join(buf, "\n"),
		"uptime_sec": uptimeSec(),
	})
}

// configPatch 用指针区分"未提交"与"提交了零值"。
type configPatch struct {
	Listen           *string `json:"listen"`
	Token            *string `json:"token"`
	DataDir          *string `json:"data_dir"`
	ReportRatePerMin *int    `json:"report_rate_per_min"`
	FreshTimeoutMs   *int    `json:"fresh_timeout_ms"`
	FreshCooldownMs  *int    `json:"fresh_cooldown_ms"`
	RetentionDays    *int    `json:"retention_days"`
	OnlineTimeoutSec *int    `json:"online_timeout_sec"`
	GithubRepo       *string `json:"github_repo"`
	GithubMirror     *string `json:"github_mirror"`
	UpdateAutoCheck  *bool   `json:"update_auto_check"`
	UpdateAutoApply  *bool   `json:"update_auto_apply"`
	WebUIEnabled     *bool   `json:"webui_enabled"`
}

// handleSetConfig 校验并应用 GUI 提交的设置，全部热生效（监听地址换端口无需重启），
// 并以"读原文件 -> 覆盖 -> 原子写回"的方式持久化，保留文件中的其他字段。
func (a *API) handleSetConfig(w http.ResponseWriter, r *http.Request) {
	var p configPatch
	body, err := readAllLimit(r.Body, 1<<20)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "读取请求体失败"})
		return
	}
	if err := json.Unmarshal(body, &p); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "请求格式错误（需要 JSON）"})
		return
	}

	// ---- 校验 ----
	newListen := ""
	if p.Listen != nil {
		l := strings.TrimSpace(*p.Listen)
		if _, _, err := net.SplitHostPort(l); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "监听地址格式应为 host:port，例如 :8080"})
			return
		}
		if msg := validPort(l); msg != "" {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": msg})
			return
		}
		newListen = l
	}
	if p.Token != nil {
		t := strings.TrimSpace(*p.Token)
		if len(t) < 6 || len(t) > 128 || strings.ContainsAny(t, " \t\r\n") {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "Token 需为 6-128 位且不含空白字符"})
			return
		}
	}
	between := func(v, lo, hi int) bool { return v >= lo && v <= hi }
	if p.ReportRatePerMin != nil && !between(*p.ReportRatePerMin, 1, 100000) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "上报频率需在 1-100000 次/分钟之间"})
		return
	}
	if p.FreshTimeoutMs != nil && !between(*p.FreshTimeoutMs, 500, 60000) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "按需上报等待需在 500-60000 毫秒之间"})
		return
	}
	if p.FreshCooldownMs != nil && !between(*p.FreshCooldownMs, 0, 600000) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "按需上报冷却需在 0-600000 毫秒之间"})
		return
	}
	if p.RetentionDays != nil && !between(*p.RetentionDays, 1, 3650) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "保留天数需在 1-3650 之间"})
		return
	}
	if p.OnlineTimeoutSec != nil && !between(*p.OnlineTimeoutSec, 5, 86400) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "离线判定需在 5-86400 秒之间"})
		return
	}
	if p.DataDir != nil && strings.TrimSpace(*p.DataDir) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "数据目录不能为空"})
		return
	}
	if p.GithubRepo != nil {
		repo := strings.TrimSpace(*p.GithubRepo)
		if repo != "" && strings.Count(repo, "/") != 1 {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "GitHub 仓库格式应为 owner/repo"})
			return
		}
	}
	if p.GithubMirror != nil {
		m := strings.TrimSpace(*p.GithubMirror)
		if m != "" && !strings.HasPrefix(m, "http://") && !strings.HasPrefix(m, "https://") {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "下载镜像需以 http:// 或 https:// 开头"})
			return
		}
	}

	// ---- 端口热切换（先绑定新端口，失败则保留旧端口）----
	oldListen := a.cfg.GetListen()
	listenChanged := newListen != "" && newListen != oldListen
	if listenChanged && a.relisten != nil {
		if err := a.relisten(newListen); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{
				"ok":      false,
				"error":   "无法绑定新监听地址 " + newListen + "：" + err.Error() + "（已保留原监听 " + oldListen + "）",
				"listen":  oldListen,
				"current": oldListen,
			})
			return
		}
	}

	// ---- 持久化（先写文件，成功后再改内存，失败时保持原状）----
	rotated := false
	if err := a.persistConfig(p, &rotated); err != nil {
		log.Printf("[api] 保存设置失败: %v", err)
		if listenChanged && a.relisten != nil {
			// 端口已经换过去了，回滚到原端口，避免配置与实际监听不一致
			if rbErr := a.relisten(oldListen); rbErr != nil {
				log.Printf("[api] 回滚监听地址到 %s 失败: %v", oldListen, rbErr)
			}
		}
		writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "写入配置文件失败: " + err.Error()})
		return
	}

	// ---- 生效到内存（热更新，无需重启）----
	dataDirChanged := false
	a.cfg.Update(func(c *Config) {
		if newListen != "" {
			c.Listen = newListen
		}
		if p.Token != nil {
			c.Token = strings.TrimSpace(*p.Token)
			// 轮换后旧令牌立即失效：内存里的兼容字段也要一起清掉，
			// 否则旧 device_token / plugin_token 在重启前仍然能通过鉴权
			c.DeviceToken = ""
			c.PluginToken = ""
		}
		if p.DataDir != nil {
			dir := strings.TrimSpace(*p.DataDir)
			dataDirChanged = dir != c.DataDir
			c.DataDir = dir
		}
		if p.ReportRatePerMin != nil {
			c.ReportRatePerMin = *p.ReportRatePerMin
		}
		if p.FreshTimeoutMs != nil {
			c.FreshTimeoutMs = *p.FreshTimeoutMs
		}
		if p.FreshCooldownMs != nil {
			c.FreshCooldownMs = *p.FreshCooldownMs
		}
		if p.RetentionDays != nil {
			c.RetentionDays = *p.RetentionDays
		}
		if p.OnlineTimeoutSec != nil {
			c.OnlineTimeoutSec = *p.OnlineTimeoutSec
		}
		if p.GithubRepo != nil {
			c.GithubRepo = strings.TrimSpace(*p.GithubRepo)
		}
		if p.GithubMirror != nil {
			c.GithubMirror = strings.TrimSpace(*p.GithubMirror)
		}
		if p.UpdateAutoCheck != nil {
			c.UpdateAutoCheck = *p.UpdateAutoCheck
		}
		if p.UpdateAutoApply != nil {
			c.UpdateAutoApply = *p.UpdateAutoApply
		}
		if p.WebUIEnabled != nil {
			c.WebUIEnabled = *p.WebUIEnabled
		}
	})

	log.Printf("[api] 设置已更新 ip=%s listen=%v listen_changed=%v token_rotated=%v data_dir_changed=%v",
		remoteIP(r), p.Listen != nil, listenChanged, rotated, dataDirChanged)
	note := "已保存并即时生效"
	if listenChanged {
		note = "已保存并即时生效，监听端口已切换到 " + a.cfg.GetListen()
	}
	// 数据目录在启动时打开存储，修改后必须重启才生效；Web 面板开关同理（路由启动时注册）
	restartRequired := dataDirChanged || p.WebUIEnabled != nil
	if restartRequired {
		note += "，部分改动需重启服务后生效"
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":               true,
		"restart_required": restartRequired,
		"listen":           a.cfg.GetListen(),
		"listen_changed":   listenChanged,
		"note":             note,
	})
}

// persistConfig 把补丁覆盖进配置文件。轮换 Token 时同时清除旧的
// device_token / plugin_token 字段，保证文件里只剩一个有效令牌。
func (a *API) persistConfig(p configPatch, rotated *bool) error {
	m := map[string]any{}
	if data, err := os.ReadFile(a.cfg.Path()); err == nil && len(data) > 0 {
		if err := json.Unmarshal(data, &m); err != nil {
			return fmt.Errorf("现有配置文件无法解析: %w", err)
		}
	}
	if p.Listen != nil {
		m["listen"] = strings.TrimSpace(*p.Listen)
	}
	if p.Token != nil {
		m["token"] = strings.TrimSpace(*p.Token)
		delete(m, "device_token")
		delete(m, "plugin_token")
		*rotated = true
	}
	if p.DataDir != nil {
		m["data_dir"] = strings.TrimSpace(*p.DataDir)
	}
	if p.ReportRatePerMin != nil {
		m["report_rate_per_min"] = *p.ReportRatePerMin
	}
	if p.FreshTimeoutMs != nil {
		m["fresh_timeout_ms"] = *p.FreshTimeoutMs
	}
	if p.FreshCooldownMs != nil {
		m["fresh_cooldown_ms"] = *p.FreshCooldownMs
	}
	if p.RetentionDays != nil {
		m["retention_days"] = *p.RetentionDays
	}
	if p.OnlineTimeoutSec != nil {
		m["online_timeout_sec"] = *p.OnlineTimeoutSec
	}
	if p.GithubRepo != nil {
		m["github_repo"] = strings.TrimSpace(*p.GithubRepo)
	}
	if p.GithubMirror != nil {
		m["github_mirror"] = strings.TrimSpace(*p.GithubMirror)
	}
	if p.UpdateAutoCheck != nil {
		m["update_auto_check"] = *p.UpdateAutoCheck
	}
	if p.UpdateAutoApply != nil {
		m["update_auto_apply"] = *p.UpdateAutoApply
	}
	if p.WebUIEnabled != nil {
		m["webui_enabled"] = *p.WebUIEnabled
	}
	data, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return err
	}
	data = append(data, '\n')
	path := a.cfg.Path()
	if dir := filepath.Dir(path); dir != "" {
		if err := os.MkdirAll(dir, 0750); err != nil {
			return err
		}
	}
	return writeConfigFile(path, data)
}

func validPort(listen string) string {
	_, portStr, _ := net.SplitHostPort(listen)
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return "端口需为 1-65535 的数字"
	}
	return ""
}

func readAllLimit(r io.Reader, limit int64) ([]byte, error) {
	return io.ReadAll(io.LimitReader(r, limit))
}

func (a *API) handleDevices(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		var views []*DeviceView
		// include_hidden=1 供管理端查看并恢复被"移除"的设备；插件默认只看可见设备
		if r.URL.Query().Get("include_hidden") == "1" {
			views = a.store.ListAllDevices()
		} else {
			views = a.store.ListDevices()
		}
		a.hub.FillOnline(views)
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":          true,
			"devices":     views,
			"count":       len(views),
			"server_time": nowMs(),
		})
	case http.MethodPost:
		a.handleDeviceAction(w, r)
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
	}
}

// deviceActionReq 是设备管理操作请求体。
// action: hide（从列表移除，保留历史）/ unhide（恢复）/ delete（彻底删除）
type deviceActionReq struct {
	Device string `json:"device"` // 设备 ID 或设备名
	Action string `json:"action"`
}

// handleDeviceAction 实现 POST /devices：插件与 GUI 通过它移除或彻底删除设备。
func (a *API) handleDeviceAction(w http.ResponseWriter, r *http.Request) {
	var req deviceActionReq
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "请求体不是合法 JSON"})
		return
	}
	req.Device = strings.TrimSpace(req.Device)
	if req.Device == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "缺少 device（设备 ID 或设备名）"})
		return
	}
	view, _, err := a.store.GetDevice(req.Device)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	id := view.DeviceID
	switch req.Action {
	case "hide", "remove":
		if !a.store.SetDeviceHidden(id, true) {
			writeJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "设备不存在或已在移除状态"})
			return
		}
		a.hub.DropDevice(id)
		log.Printf("[admin] 已从列表移除设备 %s(%s)，历史保留", view.DeviceName, maskID(id))
	case "unhide", "restore":
		if !a.store.SetDeviceHidden(id, false) {
			writeJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "设备不存在或未处于移除状态"})
			return
		}
		log.Printf("[admin] 已恢复设备 %s(%s)", view.DeviceName, maskID(id))
	case "delete":
		if !a.store.DeleteDevice(id) {
			writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "设备不存在"})
			return
		}
		a.hub.DropDevice(id)
		log.Printf("[admin] 已彻底删除设备 %s(%s) 及其历史数据", view.DeviceName, maskID(id))
	default:
		writeJSON(w, http.StatusBadRequest, map[string]any{
			"ok": false, "error": "未知 action，可选 hide / unhide / delete",
		})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":          true,
		"action":      req.Action,
		"device_id":   id,
		"device_name": view.DeviceName,
	})
}

// handleStatus implements GET /status?device=<id|name>&fresh=0|1&timeout_ms=N
func (a *API) handleStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	idOrName := r.URL.Query().Get("device")
	fresh := r.URL.Query().Get("fresh") == "1" || r.URL.Query().Get("fresh") == "true"

	view, _, err := a.store.GetDevice(idOrName)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	a.hub.FillOnline([]*DeviceView{view})

	timeout := time.Duration(a.cfg.GetFreshTimeoutMs()) * time.Millisecond
	if t := r.URL.Query().Get("timeout_ms"); t != "" {
		if n, err := strconv.Atoi(t); err == nil && n >= 500 && n <= 15000 {
			timeout = time.Duration(n) * time.Millisecond
		}
	}

	resp := map[string]any{
		"ok":          true,
		"device":      view,
		"server_time": nowMs(),
	}
	lastReportAt := view.LastReportAt
	resp["last_report_at"] = lastReportAt

	staleAfter := int64(a.cfg.GetOnlineTimeoutSec())
	if staleAfter < 300 {
		staleAfter = 300
	}
	stale := lastReportAt > 0 && nowMs()-lastReportAt > staleAfter*1000
	resp["stale"] = stale

	switch {
	case fresh && view.Online:
		freshStart := time.Now()
		rep, err := a.hub.RequestReport(view.DeviceID, "plugin fresh query from "+remoteIP(r), timeout)
		if err != nil {
			resp["data_source"] = "cache"
			resp["note"] = err.Error()
			resp["report"] = view.LastReport
			log.Printf("[api] fresh 查询降级缓存 device=%s(%s) 等待=%s err=%v",
				view.DeviceName, maskID(view.DeviceID), time.Since(freshStart).Round(time.Millisecond), err)
		} else {
			resp["data_source"] = "live"
			resp["report"] = rep
			resp["note"] = ""
			log.Printf("[api] fresh 查询成功（实时） device=%s(%s) 耗时=%s",
				view.DeviceName, maskID(view.DeviceID), time.Since(freshStart).Round(time.Millisecond))
			// refresh the view so last_report_at reflects the fresh report
			if v2, _, err := a.store.GetDevice(view.DeviceID); err == nil {
				a.hub.FillOnline([]*DeviceView{v2})
				resp["device"] = v2
				resp["last_report_at"] = v2.LastReportAt
			}
			// 刚拿到实时上报，就不能再沿用切换前算出来的 stale=true
			resp["stale"] = false
		}
	case fresh && !view.Online:
		resp["data_source"] = "cache"
		resp["report"] = view.LastReport
		resp["note"] = "设备离线，已返回最近缓存"
		log.Printf("[api] fresh 查询返回缓存 device=%s(%s)（设备离线）",
			view.DeviceName, maskID(view.DeviceID))
	default:
		resp["data_source"] = "cache"
		resp["report"] = view.LastReport
		resp["note"] = ""
	}

	if resp["report"] == nil {
		resp["data_source"] = "none"
	}
	writeJSON(w, http.StatusOK, resp)
}

// handleMeasure asks a device to trigger a watch measurement (heart rate /
// blood pressure / SpO2) and waits for the device to report once the result
// lands. Requires the plugin token.
//
//	POST /measure  {"device":"<id|名称>","measure":"heart_rate|blood_pressure|spo2","timeout_ms":5000..180000}
func (a *API) handleMeasure(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var body struct {
		Device    string `json:"device"`
		Measure   string `json:"measure"`
		TimeoutMs int    `json:"timeout_ms"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "请求体解析失败"})
		return
	}
	idOrName := strings.TrimSpace(body.Device)
	if idOrName == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "缺少 device"})
		return
	}
	kind := strings.TrimSpace(body.Measure)
	label, ok := MeasureKinds[kind]
	if !ok {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "measure 只能是 heart_rate / blood_pressure / spo2"})
		return
	}

	view, _, err := a.store.GetDevice(idOrName)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	a.hub.FillOnline([]*DeviceView{view})

	// 测量耗时远长于按需上报：默认 130 秒（设备端测量超时 120 秒），允许 5~180 秒
	timeout := 130 * time.Second
	if body.TimeoutMs >= 5000 && body.TimeoutMs <= 180000 {
		timeout = time.Duration(body.TimeoutMs) * time.Millisecond
	}

	resp := map[string]any{
		"ok":            true,
		"device":        view,
		"measure":       kind,
		"measure_label": label,
		"server_time":   nowMs(),
	}

	if !view.Online {
		resp["ok"] = false
		resp["error"] = "设备离线，未下发测量命令"
		resp["data_source"] = "cache"
		resp["report"] = view.LastReport
		resp["note"] = "设备离线，未下发测量命令"
		writeJSON(w, http.StatusOK, resp)
		return
	}

	start := time.Now()
	rep, err := a.hub.RequestMeasure(view.DeviceID, kind, timeout)
	if err != nil {
		resp["ok"] = false
		resp["error"] = err.Error()
		resp["data_source"] = "cache"
		resp["note"] = err.Error()
		resp["report"] = view.LastReport
		// 手表忙（自己在后台测量/同步）是最常见的失败原因，此时最近一次上报里
		// 往往就有刚测出来的读数，带上给插件直接展示，别让用户空手而归
		if cached := cachedMetrics(view.LastReport); cached != nil {
			resp["cached"] = cached
		}
		log.Printf("[api] 测量失败 device=%s(%s) measure=%s 等待=%s err=%v",
			view.DeviceName, maskID(view.DeviceID), kind, time.Since(start).Round(time.Millisecond), err)
	} else {
		resp["data_source"] = "live"
		resp["report"] = rep
		resp["note"] = ""
		log.Printf("[api] 测量完成 device=%s(%s) measure=%s 耗时=%s",
			view.DeviceName, maskID(view.DeviceID), kind, time.Since(start).Round(time.Millisecond))
		if v2, _, err := a.store.GetDevice(view.DeviceID); err == nil {
			a.hub.FillOnline([]*DeviceView{v2})
			resp["device"] = v2
		}
	}
	if resp["report"] == nil {
		resp["data_source"] = "none"
	}
	writeJSON(w, http.StatusOK, resp)
}

// cachedMetrics 提取最近一次上报里的测量值，供测量失败时回退展示。
// 返回 nil 表示没有可用读数（只有时间戳不算）。
func cachedMetrics(rep *Report) map[string]any {
	if rep == nil || rep.Payload.Watch == nil {
		return nil
	}
	w := rep.Payload.Watch
	m := map[string]any{"at": rep.Timestamp}
	if w.HeartRate > 0 {
		m["heart_rate"] = w.HeartRate
	}
	if w.BloodPressure != "" {
		m["blood_pressure"] = w.BloodPressure
	}
	if w.SpO2 > 0 {
		m["spo2"] = w.SpO2
	}
	if len(m) > 1 && w.UpdatedAt > 0 {
		m["measured_at"] = w.UpdatedAt
	}
	if len(m) <= 1 {
		return nil
	}
	return m
}

// handleHTTPReport is the HTTP fallback ingest for devices without a live
// WebSocket (e.g. the WorkManager degraded mode on Android 15 after the
// dataSync foreground-service time budget is exhausted).
func (a *API) handleHTTPReport(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var msg deviceMsg
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxMsgSize)).Decode(&msg); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "bad json"})
		return
	}
	if msg.DeviceID == "" || msg.Payload == nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "device_id and payload required"})
		return
	}
	deviceID, deviceName, _ := normalizeDevice(msg.DeviceID, msg.DeviceName, "")
	// HTTP 兜底通道同样受每设备上报频率限制，避免绕过 WS 的 allowReport 刷数据/写盘
	if !a.hub.allowReport(deviceID) {
		w.Header().Set("Retry-After", "60")
		writeJSON(w, http.StatusTooManyRequests, map[string]any{"ok": false, "error": "rate limited"})
		return
	}
	rep := &Report{Timestamp: msg.Timestamp, RequestID: msg.RequestID, Payload: *msg.Payload}
	if rep.Timestamp <= 0 || rep.Timestamp > nowMs()+60_000 {
		rep.Timestamp = nowMs()
	}
	if rep.Payload.BatteryLevel < -1 || rep.Payload.BatteryLevel > 100 {
		rep.Payload.BatteryLevel = -1
	}
	d := a.store.ApplyReport(deviceID, deviceName, rep)
	missing := ""
	if m := missingPayloadFields(&rep.Payload); m != "" {
		missing = m
	}
	log.Printf("[report] 设备 %s(%s) HTTP上报 %s%s",
		d.DeviceName, maskID(d.DeviceID), payloadSummary(&rep.Payload), missing)
	a.hub.broadcast("device_update", map[string]any{"device": d, "report": rep}, nil)
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "server_time": nowMs()})
}

// ---- admin: update ----

func (a *API) handleUpdateCheck(w http.ResponseWriter, r *http.Request) {
	rel, err := CheckLatestRelease(a.cfg)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":               true,
		"current":          version,
		"latest":           rel.Tag,
		"update_available": NewerThan(rel.Tag, releaseTag),
		"notes":            rel.Notes,
		"published_at":     rel.PublishedAt,
	})
}

// selfUpdatePrecheck 预检安装目录是否可写。
// deb 安装时 systemd 的 ProtectSystem=strict 会把 /usr 挂成只读，
// 自更新替换二进制必然失败；提前失败并给出可操作的原因，
// 而不是先回"正在更新"再在后台悄悄失败。
func selfUpdatePrecheck() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	if exe, err = filepath.Abs(exe); err != nil {
		return err
	}
	dir := filepath.Dir(exe)
	f, err := os.CreateTemp(dir, ".mugshot-update-*")
	if err != nil {
		return fmt.Errorf("安装目录 %s 不可写（%v）", dir, err)
	}
	name := f.Name()
	_ = f.Close()
	_ = os.Remove(name)
	return nil
}

func (a *API) handleUpdate(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	// 可选请求体：{"sudo_password":"…"}。管理端在安装目录不可写时用它提权替换二进制。
	var body struct {
		SudoPassword string `json:"sudo_password"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(io.LimitReader(r.Body, 4<<10)).Decode(&body)
	}
	sudoPassword := strings.TrimSpace(body.SudoPassword)

	if !updateMu.TryLock() {
		writeJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "已有一次更新正在进行，请稍后再试"})
		return
	}
	// 更新流程结束（含失败）才释放；进程退出后锁自然消失
	defer updateMu.Unlock()

	rel, err := CheckLatestReleaseForce(a.cfg)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	if !NewerThan(rel.Tag, releaseTag) {
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "updated": false, "current": version, "latest": rel.Tag, "note": "已是最新版本"})
		return
	}

	if preErr := selfUpdatePrecheck(); preErr == nil {
		// 安装目录可写：直接原地替换，不需要提权
		if err := SelfUpdate(a.cfg, rel); err != nil {
			log.Printf("[update] 自更新失败: %v", err)
			writeJSON(w, http.StatusInternalServerError, map[string]any{
				"ok":      false,
				"error":   "自更新失败：" + err.Error(),
				"can_sudo": false,
				"hint":    "可在桌面 GUI 点「手动更新服务端」改用 deb 升级（deb 文件名带版本，不受镜像缓存影响）",
			})
			return
		}
	} else {
		log.Printf("[update] 安装目录不可写（%v）", preErr)
		// 首选：交给 root 侧的 mugshot-update.path/.service 助手执行（标准 systemd 安装）
		if sudoPassword == "" && UpdateHelperInstalled() {
			staged, err := StageUpdate(a.cfg, rel)
			if err != nil {
				log.Printf("[update] 暂存新二进制失败: %v", err)
				writeJSON(w, http.StatusInternalServerError, map[string]any{
					"ok":     false,
					"error":  "准备更新失败：" + err.Error(),
					"hint":   "检查数据目录磁盘空间与网络；也可以改用管理端填 sudo 密码的方式",
					"can_sudo": true,
				})
				return
			}
			reqPath, err := WriteUpdateRequest(a.cfg, staged, rel)
			if errors.Is(err, ErrNoAssetDigest) {
				log.Printf("[update] 该 Release 资产缺少 digest，无法走 root 助手: %v", err)
				writeJSON(w, http.StatusForbidden, map[string]any{
					"ok":       false,
					"error":    "该版本资产没有 GitHub digest，无法免密更新",
					"can_sudo": true,
					"hint":     "请用桌面 GUI 的「手动更新服务端」下载 deb/二进制覆盖安装，或在管理端填 sudo 密码",
				})
				return
			}
			if err != nil {
				log.Printf("[update] 写更新请求失败: %v", err)
				writeJSON(w, http.StatusInternalServerError, map[string]any{
					"ok":     false,
					"error":  "提交更新请求失败：" + err.Error(),
					"hint":   "数据目录不可写？请检查 /var/lib/mugshot 或安装目录的权限",
					"can_sudo": true,
				})
				return
			}
			log.Printf("[update] 已暂存 %s 并提交更新请求 %s，等待 root 助手执行", rel.Tag, reqPath)
			// 不退出进程：由助手替换并重启，这里先回包让管理端轮询版本变化
			writeJSON(w, http.StatusAccepted, map[string]any{
				"ok":      true,
				"pending": true,
				"updated": false,
				"to":      rel.Tag,
				"note":    "已下载并校验新版本，等待系统更新助手替换并重启（约 10 秒）",
			})
			return
		}
		if sudoPassword == "" {
			// 没有系统助手又不是可写目录：只能让用户在管理端补 sudo 密码
			writeJSON(w, http.StatusForbidden, map[string]any{
				"ok":       false,
				"error":    "安装目录不可写：" + preErr.Error(),
				"can_sudo": true,
				"hint":     "在管理端「关于 → 服务器 sudo 密码」里填好密码再点更新；若是 systemd 安装，升级服务端后会自动带上免密码的更新助手",
			})
			return
		}
		if err := SelfUpdateWithSudo(a.cfg, rel, sudoPassword); err != nil {
			log.Printf("[update] 提权更新失败: %v", err)
			writeJSON(w, http.StatusInternalServerError, map[string]any{
				"ok":       false,
				"error":    "提权更新失败：" + err.Error(),
				"can_sudo": true,
				"hint":     "检查管理端里填的 sudo 密码是否正确，以及运行服务端的用户是否在 sudoers；deb 安装的 /usr 只读，需要改用 install.sh 装到 /opt/mugshot",
			})
			return
		}
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":      true,
		"updated": true,
		"from":    version,
		"to":      rel.Tag,
		"note":    "已下载并校验新版本二进制，进程将自动重启",
	})
	go func() {
		time.Sleep(time.Second) // let the response flush
		log.Printf("[update] 已更新到 %s，退出进程由 systemd Restart=always 拉起新版本", rel.Tag)
		a.hub.Close()
		a.store.Close()
		osExit(0)
	}()
}

// updateMu 保证同一时刻只有一次更新流程，避免并发提权替换把二进制写坏
var updateMu sync.Mutex

var osExit = os.Exit
