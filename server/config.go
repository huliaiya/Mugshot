package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

// Config holds all server settings. It is loaded from (in order of priority):
//  1. environment variables (MUGSHOT_*)
//  2. JSON config file (default ./config.json)
//  3. built-in defaults
//
// Tokens are secrets: if they are not configured, the server generates random
// ones and persists them into the config file. Logs never print full tokens.
type Config struct {
	Listen  string `json:"listen"`   // HTTP/WS listen address
	DataDir string `json:"data_dir"` // persistence directory
	// Token 是 App / 插件 / GUI 共用的唯一令牌。device_token 与 plugin_token
	// 是历史字段：仅作兼容保留（读取旧配置文件时迁移到 Token，鉴权时仍然接受），
	// 新配置文件只写 token。
	Token            string `json:"token"`
	DeviceToken      string `json:"device_token,omitempty"` // 旧版安卓设备令牌（兼容）
	PluginToken      string `json:"plugin_token,omitempty"` // 旧版插件令牌（兼容）
	ReportRatePerMin int    `json:"report_rate_per_min"`    // per-device report rate cap
	FreshTimeoutMs   int    `json:"fresh_timeout_ms"`       // how long /status?fresh=1 waits for the device
	FreshCooldownMs  int    `json:"fresh_cooldown_ms"`      // min interval between request_report per device
	RetentionDays    int    `json:"retention_days"`         // prune devices unseen for this many days
	OnlineTimeoutSec int    `json:"online_timeout_sec"`     // no data for this long => treat as stale/offline
	GithubRepo       string `json:"github_repo"`            // "owner/repo" used by the update checker
	GithubMirror     string `json:"github_mirror"`          // optional download mirror prefix, e.g. https://ghfast.top
	UpdateAutoCheck  bool   `json:"update_auto_check"`      // check GitHub Releases at startup + daily
	UpdateAutoApply  bool   `json:"update_auto_apply"`      // dangerous: auto self-update when newer release found
	// WebUIEnabled 控制是否对外提供浏览器管理面板（/ui/）。
	// 默认关闭：管理只走 Mugshot 管理端 App 与桌面 GUI，网页入口不再暴露。
	// 需要时可在配置文件写 "webui_enabled": true 或设环境变量 MUGSHOT_WEBUI=1。
	WebUIEnabled bool `json:"webui_enabled"`

	path string `json:"-"` // resolved config file path (not serialized)

	// mu 保护运行期会被 GUI 热更新的字段。配置在启动阶段加载时无需加锁，
	// 服务跑起来之后所有读写都走下面的 getter / Update，避免并发读写撕裂。
	mu sync.RWMutex
}

// Path returns the resolved config file path used at load time.
func (c *Config) Path() string { return c.path }

// Update 在锁内修改配置。运行期的设置热更新都走这里，
// 调用方拿到的是配置本体，可以直接改字段。
func (c *Config) Update(fn func(*Config)) {
	c.mu.Lock()
	defer c.mu.Unlock()
	fn(c)
}

// GetListen 返回当前监听地址。
func (c *Config) GetListen() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.Listen
}

// GetToken 返回统一令牌。
func (c *Config) GetToken() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.Token
}

// GetDeviceToken 返回兼容用的旧设备令牌。
func (c *Config) GetDeviceToken() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.DeviceToken
}

// GetPluginToken 返回兼容用的旧插件令牌。
func (c *Config) GetPluginToken() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.PluginToken
}

// GetDataDir 返回数据目录。
func (c *Config) GetDataDir() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.DataDir
}

// GetReportRatePerMin 返回单设备每分钟上报上限。
func (c *Config) GetReportRatePerMin() int {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.ReportRatePerMin
}

// GetFreshTimeoutMs 返回按需上报等待超时。
func (c *Config) GetFreshTimeoutMs() int {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.FreshTimeoutMs
}

// GetFreshCooldownMs 返回按需上报冷却时间。
func (c *Config) GetFreshCooldownMs() int {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.FreshCooldownMs
}

// GetRetentionDays 返回设备数据保留天数。
func (c *Config) GetRetentionDays() int {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.RetentionDays
}

// GetOnlineTimeoutSec 返回离线判定秒数。
func (c *Config) GetOnlineTimeoutSec() int {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.OnlineTimeoutSec
}

// GetGithubRepo 返回更新检查使用的仓库。
func (c *Config) GetGithubRepo() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.GithubRepo
}

// GetGithubMirror 返回下载镜像前缀。
func (c *Config) GetGithubMirror() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.GithubMirror
}

// GetUpdateAutoCheck 返回是否自动检查更新。
func (c *Config) GetUpdateAutoCheck() bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.UpdateAutoCheck
}

// GetUpdateAutoApply 返回是否自动应用更新。
func (c *Config) GetUpdateAutoApply() bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.UpdateAutoApply
}

// DeviceTokenValid 判断设备令牌是否有效：统一 token 或旧 device_token 都接受。
func (c *Config) DeviceTokenValid(got string) bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return tokenEqual(got, c.Token) || tokenEqual(got, c.DeviceToken)
}

// PluginTokenValid 判断插件令牌是否有效：统一 token 或旧 plugin_token 都接受。
func (c *Config) PluginTokenValid(got string) bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return tokenEqual(got, c.Token) || tokenEqual(got, c.PluginToken)
}

// GetWebUIEnabled 返回是否对外提供浏览器管理面板。
func (c *Config) GetWebUIEnabled() bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.WebUIEnabled
}

func DefaultConfig() *Config {
	return &Config{
		Listen:           ":8080",
		DataDir:          "./data",
		ReportRatePerMin: 30,
		FreshTimeoutMs:   5000,
		FreshCooldownMs:  5000,
		RetentionDays:    7,
		OnlineTimeoutSec: 120,
		UpdateAutoCheck:  true,
	}
}

// LoadConfig reads the config file (if any), applies env overrides, and makes
// sure tokens exist (generating + persisting them when missing).
func LoadConfig(explicitPath string) (*Config, error) {
	cfg := DefaultConfig()

	path := explicitPath
	if path == "" {
		path = os.Getenv("MUGSHOT_CONFIG")
	}
	if path == "" {
		path = "config.json"
	}

	if data, err := os.ReadFile(path); err == nil {
		if err := json.Unmarshal(data, cfg); err != nil {
			return nil, fmt.Errorf("解析配置文件 %s: %w", path, err)
		}
	} else if explicitPath != "" || os.Getenv("MUGSHOT_CONFIG") != "" {
		return nil, fmt.Errorf("读取配置文件 %s: %w", path, err)
	}
	cfg.path = path

	// environment overrides
	applyEnv(cfg)

	// 统一 Token：旧配置只写了 device_token / plugin_token 时迁移到 token；
	// 旧字段原样保留在文件里，鉴权时继续接受，升级后两端无需立刻改配置。
	changed := false
	if cfg.Token == "" {
		if cfg.PluginToken != "" {
			cfg.Token = cfg.PluginToken
		} else {
			cfg.Token = cfg.DeviceToken
		}
		changed = cfg.Token != ""
	}
	if cfg.Token == "" {
		cfg.Token = randomToken()
		changed = true
		logGenerated("token")
	}
	if changed {
		if err := SaveConfig(cfg, path); err != nil {
			logConfigWrite(path, err)
		}
	}
	return cfg, nil
}

func SaveConfig(cfg *Config, path string) error {
	data, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0750); err != nil {
		return err
	}
	return writeConfigFile(path, append(data, '\n'))
}

// writeConfigFile 写配置文件：优先"临时文件 + rename"原子替换；
// 目录不可写时回退为原地覆写（配置文件本身可写即可），避免只读目录导致设置保存失败。
func writeConfigFile(path string, data []byte) error {
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err == nil {
		if err := os.Rename(tmp, path); err == nil {
			return nil
		}
		_ = os.Remove(tmp)
	}
	if err := os.WriteFile(path, data, 0600); err != nil {
		return err
	}
	return nil
}

func applyEnv(cfg *Config) {
	envStr := func(key string, dst *string) {
		if v := strings.TrimSpace(os.Getenv(key)); v != "" {
			*dst = v
		}
	}
	envInt := func(key string, dst *int) {
		if v := strings.TrimSpace(os.Getenv(key)); v != "" {
			var n int
			if _, err := fmt.Sscanf(v, "%d", &n); err == nil {
				*dst = n
			}
		}
	}
	envBool := func(key string, dst *bool) {
		v := strings.ToLower(strings.TrimSpace(os.Getenv(key)))
		switch v {
		case "1", "true", "yes", "on":
			*dst = true
		case "0", "false", "no", "off":
			*dst = false
		}
	}

	envStr("MUGSHOT_LISTEN", &cfg.Listen)
	envStr("MUGSHOT_DATA_DIR", &cfg.DataDir)
	envStr("MUGSHOT_TOKEN", &cfg.Token)
	envStr("MUGSHOT_DEVICE_TOKEN", &cfg.DeviceToken)
	envStr("MUGSHOT_PLUGIN_TOKEN", &cfg.PluginToken)
	envStr("MUGSHOT_GITHUB_REPO", &cfg.GithubRepo)
	envStr("MUGSHOT_GITHUB_MIRROR", &cfg.GithubMirror)
	envInt("MUGSHOT_REPORT_RATE_PER_MIN", &cfg.ReportRatePerMin)
	envInt("MUGSHOT_FRESH_TIMEOUT_MS", &cfg.FreshTimeoutMs)
	envInt("MUGSHOT_FRESH_COOLDOWN_MS", &cfg.FreshCooldownMs)
	envInt("MUGSHOT_RETENTION_DAYS", &cfg.RetentionDays)
	envInt("MUGSHOT_ONLINE_TIMEOUT_SEC", &cfg.OnlineTimeoutSec)
	envBool("MUGSHOT_UPDATE_AUTO_CHECK", &cfg.UpdateAutoCheck)
	envBool("MUGSHOT_UPDATE_AUTO_APPLY", &cfg.UpdateAutoApply)
	envBool("MUGSHOT_WEBUI", &cfg.WebUIEnabled)
}

func randomToken() string {
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return fmt.Sprintf("mugshot-%d", timeNowUnixNano())
	}
	return hex.EncodeToString(buf)
}

func maskToken(tok string) string {
	if len(tok) <= 4 {
		return "****"
	}
	return tok[:4] + "****"
}

// The next two helpers exist so that this file does not print full tokens;
// they log through the standard logger.
func logGenerated(name string) {
	log.Printf("[config] 未配置 %s，已自动生成随机 token 并写入配置文件（日志不显示完整值）", name)
}

func logConfigWrite(path string, err error) {
	log.Printf("[config] 配置文件写入失败 path=%s err=%v（token 仅存在于本次进程，重启会重新生成，请手动配置）", path, err)
}
