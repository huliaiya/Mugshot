package main

import (
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

func timeNowUnixNano() int64 { return time.Now().UnixNano() }
func nowMs() int64           { return time.Now().UnixMilli() }

// missingPayloadFields 列出本次上报里没采集到的字段及原因，供日志提示。
// 空表示本次上报字段齐全。与 Android 端 StatusCollector.missingFields 对应。
func missingPayloadFields(p *ReportPayload) string {
	if p == nil {
		return "（空 payload）"
	}
	var missing []string
	if p.ForegroundApp == "" && p.ForegroundPackage == "" {
		missing = append(missing, "前台应用(未授权使用情况访问权限/息屏)")
	}
	if p.BatteryLevel < 0 {
		missing = append(missing, "电池电量(本机读不到)")
	}
	if p.NetworkType == "" || p.NetworkType == "none" {
		missing = append(missing, "网络(当前无活动网络)")
	}
	if len(missing) == 0 {
		return ""
	}
	return " 缺失字段: " + strings.Join(missing, "、")
}

// payloadSummary 生成一行上报摘要，供 WS 与 HTTP 上报日志共用，保证两条
// 通道的字段口径一致。multi 为多窗口同时可见的应用数（>1 时 app 列出全部）。
func payloadSummary(p *ReportPayload) string {
	if p == nil {
		return "payload=空"
	}
	apps := p.ForegroundApp
	if len(p.ForegroundApps) > 1 {
		names := make([]string, 0, len(p.ForegroundApps))
		for _, a := range p.ForegroundApps {
			n := a.App
			if n == "" {
				n = a.Package
			}
			names = append(names, n)
		}
		apps = strings.Join(names, "/")
	}
	temp := "-"
	if p.BatteryTempC > 0 {
		temp = fmt.Sprintf("%.1f°C", p.BatteryTempC)
	}
	return fmt.Sprintf("app=%q multi=%d usage=%d bg=%d screen=%v battery=%d%% temp=%s %s net=%s ver=%s",
		apps, len(p.ForegroundApps), len(p.Usage24h), len(p.BackgroundApps), p.ScreenOn, p.BatteryLevel, temp, p.BatteryStatus, p.NetworkType, p.AppVersion)
}

// UsageApp is one entry of usage_24h: an app's foreground time over the
// trailing 24h window, in minutes. Stored with the device's latest report so
// the plugin can render usage stats without waking the phone.
type UsageApp struct {
	Pkg        string `json:"pkg"`
	App        string `json:"app"`
	Min        int64  `json:"min"`
	Count      int64  `json:"count,omitempty"`        // 24h 前台启动次数（ACTIVITY_RESUMED 计数）
	LastUsedAt int64  `json:"last_used_at,omitempty"` // 该应用最后一次使用时间（毫秒）
}

// ForegroundAppInfo is one entry of foreground_apps: an app visible on screen
// at the same time as the focused one (split screen / floating window).
type ForegroundAppInfo struct {
	App     string `json:"app,omitempty"`
	Package string `json:"package,omitempty"`
}

// WatchInfo is the paired HryFine watch snapshot bundled with a report when the
// user enabled watch sync. Values are read-only readings; -1 / empty means the
// watch did not report that field during the last sync.
type WatchInfo struct {
	Connected     bool   `json:"connected"`
	Name          string `json:"name,omitempty"`
	Battery       int    `json:"battery,omitempty"`
	Firmware      string `json:"firmware,omitempty"`
	Project       string `json:"project,omitempty"`
	Protocol      string `json:"protocol,omitempty"`
	Features      string `json:"features,omitempty"`
	Steps         int    `json:"steps,omitempty"`
	DistanceM     int    `json:"distance_m,omitempty"`
	Kcal          int    `json:"kcal,omitempty"`
	HeartRate     int    `json:"heart_rate,omitempty"`
	BloodPressure string `json:"blood_pressure,omitempty"`
	SpO2          int    `json:"spo2,omitempty"`
	SleepMin      int    `json:"sleep_min,omitempty"`
	SleepLightMin int    `json:"sleep_light_min,omitempty"`
	SleepDeepMin  int    `json:"sleep_deep_min,omitempty"`
	SleepAwakeMin int    `json:"sleep_awake_min,omitempty"`
	SleepStart    string `json:"sleep_start,omitempty"`
	SleepEnd      string `json:"sleep_end,omitempty"`
	SleepDate     string `json:"sleep_date,omitempty"`
	SedentaryOn   *bool  `json:"sedentary_on,omitempty"`
	RaiseWristOn  *bool  `json:"raise_wrist_on,omitempty"`
	UpdatedAt     int64  `json:"updated_at,omitempty"`
}

// ReportPayload is the minimal device status snapshot. Fields are collected
// automatically by the Android app; nothing beyond what the feature needs is
// ever uploaded (no user input, no screen text, no clipboard).
type ReportPayload struct {
	ForegroundPackage   string              `json:"foreground_package,omitempty"`
	ForegroundApp       string              `json:"foreground_app,omitempty"`
	ForegroundActivity  string              `json:"foreground_activity,omitempty"`  // current focused activity (pkg/class)
	ForegroundApps      []ForegroundAppInfo `json:"foreground_apps,omitempty"`      // multi-window visible apps, focused first
	BackgroundApps      []ForegroundAppInfo `json:"background_apps,omitempty"`      // recently used, not on screen (top 5)
	BackgroundProcesses []ForegroundAppInfo `json:"background_processes,omitempty"` // live third-party processes (root/shizuku)
	DataSource          string              `json:"data_source,omitempty"`          // final source used for foreground: root/shizuku/accessibility/usage_events/usage_stats
	Usage24h            []UsageApp          `json:"usage_24h,omitempty"`            // per-app foreground time, trailing 24h, all apps
	ForegroundSinceMs   int64               `json:"foreground_since_ms,omitempty"`  // 当前前台应用进入前台的时间戳
	ScreenOn24hMin      int64               `json:"screen_on_24h_min,omitempty"`    // 最近 24 小时亮屏时长（分钟）
	UnlockCount24h      int64               `json:"unlock_count_24h,omitempty"`     // 最近 24 小时解锁次数
	LaunchCount24h      int64               `json:"launch_count_24h,omitempty"`     // 最近 24 小时应用打开总次数
	ScreenOn            bool                `json:"screen_on"`
	BatteryLevel        int                 `json:"battery_level"`            // 0-100, -1 unknown
	BatteryTempC        float64             `json:"battery_temp_c,omitempty"` // battery temperature, celsius
	BatteryStatus       string              `json:"battery_status"`           // charging|full|discharging|unknown
	Charging            bool                `json:"charging"`
	ChargingSource      string              `json:"charging_source"` // ac|usb|wireless|none
	NetworkType         string              `json:"network_type"`    // wifi|mobile|none
	NetworkDetail       string              `json:"network_detail,omitempty"`
	DeviceModel         string              `json:"device_model,omitempty"`
	AppVersion          string              `json:"app_version,omitempty"`
	Watch               *WatchInfo          `json:"watch,omitempty"` // 已开启的手表同步数据
}

// Report is one status submission.
type Report struct {
	Timestamp int64         `json:"timestamp"` // ms
	RequestID string        `json:"request_id,omitempty"`
	Payload   ReportPayload `json:"payload"`
}

type NameChange struct {
	Name      string `json:"name"`
	ChangedAt int64  `json:"changed_at"`
}

type HistoryEntry struct {
	At      int64  `json:"at"`
	App     string `json:"app"`
	Battery int    `json:"battery"`
	Screen  bool   `json:"screen"` // true=亮屏
}

// Device is the persistent per-device record.
type Device struct {
	DeviceID      string         `json:"device_id"`
	DeviceName    string         `json:"device_name"`
	Model         string         `json:"model,omitempty"`
	FirstSeen     int64          `json:"first_seen"`
	LastHeartbeat int64          `json:"last_heartbeat"`
	LastReportAt  int64          `json:"last_report_at"`
	LastReport    *Report        `json:"last_report,omitempty"`
	NameHistory   []NameChange   `json:"name_history,omitempty"`
	ReportCount   int64          `json:"report_count"`
	FreshCount    int64          `json:"fresh_count"`
	Recent        []HistoryEntry `json:"recent,omitempty"` // capped ring of recent reports
	// Hidden 表示用户从列表里“移除”了该设备：记录与历史仍保留，
	// 列表查询不再返回；设备下次注册或上报时自动清除，重新出现在列表里。
	Hidden bool `json:"hidden,omitempty"`
}

// DeviceView is what the API returns: persistent record + live online flag.
type DeviceView struct {
	Device
	Online bool `json:"online"`
}

// Store is an embedded JSON-file backed device table. It satisfies the
// "SQLite or embedded KV" requirement with zero external dependencies: the
// whole table lives in memory behind a RWMutex and is flushed atomically to
// data/devices.json (tmp file + rename) when dirty.
type Store struct {
	mu       sync.RWMutex
	flushMu  sync.Mutex // 串行化落盘，避免 FlushLoop 与 Close 同时写同一个临时文件
	cfg      *Config
	file     string
	devices  map[string]*Device
	dirty    bool
	stopOnce sync.Once
	stopCh   chan struct{}
}

const maxRecent = 50

func OpenStore(cfg *Config) (*Store, error) {
	s := &Store{
		cfg:     cfg,
		file:    filepath.Join(cfg.DataDir, "devices.json"),
		devices: map[string]*Device{},
		stopCh:  make(chan struct{}),
	}
	if err := os.MkdirAll(cfg.DataDir, 0750); err != nil {
		return nil, err
	}
	data, err := os.ReadFile(s.file)
	if err == nil {
		if err := json.Unmarshal(data, &s.devices); err != nil {
			// keep a backup of the corrupted file, start fresh
			backup := s.file + ".corrupt." + fmt.Sprint(timeNowUnixNano())
			_ = os.Rename(s.file, backup)
			log.Printf("[store] 设备表损坏，已备份到 %s 并重建", backup)
			s.devices = map[string]*Device{}
		}
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	n := len(s.devices)
	for _, d := range s.devices {
		// 兼容旧数据：早于 last_report_at 字段的版本只存了 last_report，
		// 这里补齐时间戳，避免插件把有历史上报的设备显示成“从未上报”。
		if d.LastReportAt == 0 && d.LastReport != nil {
			d.LastReportAt = d.LastReport.Timestamp
		}
		if d.LastHeartbeat == 0 {
			d.LastHeartbeat = d.LastReportAt
		}
		if d.LastHeartbeat == 0 {
			d.LastHeartbeat = d.FirstSeen
		}
		if d.LastReportAt > 0 || d.LastHeartbeat > 0 {
			s.dirty = true
		}
	}
	if n > 0 {
		log.Printf("[store] 已加载 %d 台设备记录", n)
	}
	s.pruneExpired()
	return s, nil
}

// ---- device operations ----

// UpsertFromRegister creates or refreshes a device on registration.
func (s *Store) UpsertFromRegister(deviceID, deviceName, model string) *Device {
	s.mu.Lock()
	defer s.mu.Unlock()
	d := s.devices[deviceID]
	if d == nil {
		d = &Device{
			DeviceID:  deviceID,
			FirstSeen: nowMs(),
		}
		s.devices[deviceID] = d
	}
	if deviceName != "" && deviceName != d.DeviceName {
		if d.DeviceName != "" {
			d.NameHistory = append(d.NameHistory, NameChange{Name: d.DeviceName, ChangedAt: nowMs()})
			if len(d.NameHistory) > 20 {
				d.NameHistory = d.NameHistory[len(d.NameHistory)-20:]
			}
		}
		d.DeviceName = deviceName
	}
	if model != "" {
		d.Model = model
	}
	d.Hidden = false
	d.LastHeartbeat = nowMs()
	s.dirty = true
	return cloneDevice(d)
}

// ApplyReport stores a report, tracking name changes and request-matched
// fresh reports. It returns the updated device.
func (s *Store) ApplyReport(deviceID, deviceName string, rep *Report) *Device {
	s.mu.Lock()
	defer s.mu.Unlock()
	d := s.devices[deviceID]
	if d == nil {
		d = &Device{DeviceID: deviceID, FirstSeen: nowMs()}
		s.devices[deviceID] = d
	}
	if deviceName != "" && deviceName != d.DeviceName {
		if d.DeviceName != "" {
			d.NameHistory = append(d.NameHistory, NameChange{Name: d.DeviceName, ChangedAt: nowMs()})
			if len(d.NameHistory) > 20 {
				d.NameHistory = d.NameHistory[len(d.NameHistory)-20:]
			}
		}
		d.DeviceName = deviceName
	}
	if rep.Payload.DeviceModel != "" {
		d.Model = rep.Payload.DeviceModel
	}
	d.LastReportAt = rep.Timestamp
	if d.LastReportAt == 0 {
		d.LastReportAt = nowMs()
	}
	d.LastReport = rep
	d.ReportCount++
	d.Hidden = false
	if rep.RequestID != "" {
		d.FreshCount++
	}
	recentApp := rep.Payload.ForegroundApp
	if recentApp == "" {
		recentApp = rep.Payload.ForegroundPackage
	}
	d.Recent = append(d.Recent, HistoryEntry{
		At:      rep.Timestamp,
		App:     recentApp,
		Battery: rep.Payload.BatteryLevel,
		Screen:  rep.Payload.ScreenOn,
	})
	if len(d.Recent) > maxRecent {
		d.Recent = d.Recent[len(d.Recent)-maxRecent:]
	}
	d.LastHeartbeat = nowMs()
	s.dirty = true
	return cloneDevice(d)
}

func (s *Store) TouchHeartbeat(deviceID string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if d := s.devices[deviceID]; d != nil {
		d.LastHeartbeat = nowMs()
		s.dirty = true
	}
}

// GetDeviceByID returns a copy of the device record (nil when absent).
func (s *Store) GetDeviceByID(deviceID string) *Device {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if d := s.devices[deviceID]; d != nil {
		return cloneDevice(d)
	}
	return nil
}

// GetDevice resolves a device by id or name (exact id > exact name >
// case-insensitive > unique prefix). Returns the device view plus a hint when
// the query was ambiguous.
func (s *Store) GetDevice(idOrName string) (*DeviceView, string, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	q := strings.TrimSpace(idOrName)
	if q == "" {
		return nil, "", fmt.Errorf("设备标识为空")
	}
	if d, ok := s.devices[q]; ok {
		return s.viewLocked(d), "", nil
	}
	if d := s.findByNameLocked(q, false); d != nil {
		return s.viewLocked(d), "", nil
	}
	if d := s.findByNameLocked(q, true); d != nil {
		return s.viewLocked(d), "", nil
	}
	// prefix / substring matches
	var matches []*Device
	for _, d := range s.devices {
		if strings.Contains(strings.ToLower(d.DeviceName), strings.ToLower(q)) ||
			strings.HasPrefix(strings.ToLower(d.DeviceID), strings.ToLower(q)) {
			matches = append(matches, d)
		}
	}
	if len(matches) == 1 {
		return s.viewLocked(matches[0]), "", nil
	}
	if len(matches) > 1 {
		names := make([]string, 0, len(matches))
		for _, m := range matches {
			names = append(names, m.DeviceName)
		}
		sort.Strings(names)
		return nil, "", fmt.Errorf("匹配到多台设备：%s，请使用完整设备名", strings.Join(names, "、"))
	}
	return nil, "", fmt.Errorf("未找到设备 %q", q)
}

func (s *Store) findByNameLocked(q string, foldCase bool) *Device {
	var found *Device
	for _, d := range s.devices {
		if d.DeviceName == "" {
			continue
		}
		if foldCase {
			if strings.EqualFold(d.DeviceName, q) {
				if found != nil {
					return nil // ambiguous
				}
				found = d
			}
		} else if d.DeviceName == q {
			return d
		}
	}
	return found
}

// ListDevices returns all devices sorted by name.
func (s *Store) ListDevices() []*DeviceView {
	return s.listDevices(false)
}

// ListAllDevices 返回含"已移除"设备在内的全部记录，供管理端恢复被移除的设备。
func (s *Store) ListAllDevices() []*DeviceView {
	return s.listDevices(true)
}

func (s *Store) listDevices(includeHidden bool) []*DeviceView {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*DeviceView, 0, len(s.devices))
	for _, d := range s.devices {
		if d.Hidden && !includeHidden {
			continue
		}
		out = append(out, s.viewLocked(d))
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Online != out[j].Online {
			return out[i].Online
		}
		return out[i].DeviceName < out[j].DeviceName
	})
	return out
}

// The Online flag is left false here; the hub fills it in afterwards
// (FillOnline) to avoid cross-locking between store and hub.
func (s *Store) viewLocked(d *Device) *DeviceView {
	return &DeviceView{Device: *cloneDevice(d)}
}

func cloneDevice(d *Device) *Device {
	c := *d
	if d.LastReport != nil {
		r := *d.LastReport
		c.LastReport = &r
	}
	if d.NameHistory != nil {
		c.NameHistory = append([]NameChange(nil), d.NameHistory...)
	}
	if d.Recent != nil {
		c.Recent = append([]HistoryEntry(nil), d.Recent...)
	}
	return &c
}

// SetDeviceHidden 将设备从列表移除或恢复。移除只影响列表展示，
// 记录和历史都在；设备下一次注册/上报会自动重新出现。
func (s *Store) SetDeviceHidden(deviceID string, hidden bool) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	d := s.devices[deviceID]
	if d == nil {
		return false
	}
	if d.Hidden == hidden {
		return false
	}
	d.Hidden = hidden
	s.dirty = true
	return true
}

// DeleteDevice 彻底删除设备记录及其历史数据（最近上报、名称历史等）。
func (s *Store) DeleteDevice(deviceID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.devices[deviceID]; !ok {
		return false
	}
	delete(s.devices, deviceID)
	s.dirty = true
	return true
}

// ---- persistence ----

func (s *Store) FlushLoop() {
	// 10 秒合并一次变更再落盘：上报本身 5 分钟一次，5 秒 tick 只会让同一批变更写两遍
	// （每次都要序列化整张表），放宽到 10 秒对断电丢数据窗口的影响可以忽略。
	t := time.NewTicker(10 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-s.stopCh:
			s.flush()
			return
		case <-t.C:
			s.flush()
		}
	}
}

func (s *Store) flush() {
	// 同一时刻只允许一个落盘流程，避免 FlushLoop 与 Close 并发写同一临时文件
	s.flushMu.Lock()
	defer s.flushMu.Unlock()

	s.mu.Lock()
	if !s.dirty {
		s.mu.Unlock()
		return
	}
	s.dirty = false
	data, err := json.MarshalIndent(s.devices, "", " ")
	s.mu.Unlock()
	if err != nil {
		log.Printf("[store] 序列化失败: %v", err)
		s.mu.Lock()
		s.dirty = true // 保留脏标记，下次还能重试，避免数据静默丢失
		s.mu.Unlock()
		return
	}
	tmp := s.file + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		log.Printf("[store] 写入失败: %v", err)
		s.mu.Lock()
		s.dirty = true
		s.mu.Unlock()
		return
	}
	if err := os.Rename(tmp, s.file); err != nil {
		log.Printf("[store] 原子替换失败: %v", err)
		s.mu.Lock()
		s.dirty = true
		s.mu.Unlock()
	}
}

func (s *Store) PruneLoop() {
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for {
		select {
		case <-s.stopCh:
			return
		case <-t.C:
			s.pruneExpired()
		}
	}
}

// pruneExpired removes devices not seen for retention days (data retention).
func (s *Store) pruneExpired() {
	retention := s.cfg.GetRetentionDays()
	s.mu.Lock()
	defer s.mu.Unlock()
	cutoff := nowMs() - int64(retention)*24*3600*1000
	removed := 0
	for id, d := range s.devices {
		last := d.LastHeartbeat
		if d.LastReportAt > last {
			last = d.LastReportAt
		}
		if last > 0 && last < cutoff {
			delete(s.devices, id)
			removed++
		}
	}
	if removed > 0 {
		s.dirty = true
		log.Printf("[store] 已按保留策略清理 %d 台超过 %d 天未上报的设备", removed, retention)
	}
}

func (s *Store) Close() {
	s.stopOnce.Do(func() { close(s.stopCh) })
	// 先落盘再退出：此前顺序反了（先置 closed 再 flush），flush 会因为 closed=true 直接返回，
	// 退出前最后一批数据写不进磁盘。
	s.mu.Lock()
	s.dirty = true
	s.mu.Unlock()
	s.flush()
}
