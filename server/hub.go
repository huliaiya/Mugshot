package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

const (
	// WS protocol-level keepalive: server pings, client pongs.
	pingPeriod   = 30 * time.Second
	pongWait     = 90 * time.Second
	writeWait    = 10 * time.Second
	maxMsgSize   = 256 * 1024
	sendChanSize = 64
)

// wsUpgrader 两条设备/插件 WS 连接共用。CheckOrigin 只放同源请求：
// 非浏览器客户端（App / 桌面 GUI）不带 Origin 直接放行；浏览器跨站页面
// 即使发起握手也过不了令牌校验，这里再拦一层，避免 WS 跨站劫持。
var wsUpgrader = websocket.Upgrader{
	ReadBufferSize:  4096,
	WriteBufferSize: 4096,
	CheckOrigin:     checkWSOrigin,
}

func checkWSOrigin(r *http.Request) bool {
	origin := r.Header.Get("Origin")
	if origin == "" {
		return true
	}
	o, err := url.Parse(origin)
	if err != nil {
		return false
	}
	return strings.EqualFold(o.Host, r.Host)
}

var errConnClosed = errors.New("connection closed")

// ---- envelopes ----

type deviceMsg struct {
	Type       string         `json:"type"`
	DeviceID   string         `json:"device_id,omitempty"`
	DeviceName string         `json:"device_name,omitempty"`
	Model      string         `json:"model,omitempty"`
	AppVersion string         `json:"app_version,omitempty"`
	RequestID  string         `json:"request_id,omitempty"`
	Reason     string         `json:"reason,omitempty"`
	Error      string         `json:"error,omitempty"`
	Measure    string         `json:"measure,omitempty"`
	Timestamp  int64          `json:"timestamp,omitempty"`
	Payload    *ReportPayload `json:"payload,omitempty"`
}

// ---- connection plumbing ----

type wsConn struct {
	ws        *websocket.Conn
	send      chan []byte
	closeOnce sync.Once
	dead      atomic.Bool
}

func (c *wsConn) trySend(b []byte) bool {
	if c.dead.Load() {
		return false
	}
	select {
	case c.send <- b:
		return true
	default:
		// slow consumer: drop the connection rather than blocking the hub
		c.Close()
		return false
	}
}

// Close 只置 dead 并投一个 nil 哨兵唤醒 writePump，不再 close(send)。
// 之前直接 close(send) 与 trySend 的「先查 dead 再发送」两步不是原子的：
// 另一个 goroutine 恰好在这两步之间 Close，发送那一步就会
// panic: send on closed channel，整个服务进程直接崩掉。
func (c *wsConn) Close() {
	c.closeOnce.Do(func() {
		c.dead.Store(true)
		select {
		case c.send <- nil: // 哨兵：让 writePump 立刻退出
		default: // 队列已满时 writePump 也会因为 dead 在下一轮退出
		}
	})
}

// writePump drains the send channel and sends protocol pings.
func (c *wsConn) writePump(onClose func()) {
	ticker := time.NewTicker(pingPeriod)
	defer func() {
		ticker.Stop()
		_ = c.ws.Close()
		if onClose != nil {
			onClose()
		}
	}()
	for {
		select {
		case msg, ok := <-c.send:
			if !ok || msg == nil {
				// 退出路径也要设写超时：对端网络已断时裸 WriteMessage 可能一直阻塞
				_ = c.ws.SetWriteDeadline(time.Now().Add(writeWait))
				_ = c.ws.WriteMessage(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseGoingAway, ""))
				return
			}
			_ = c.ws.SetWriteDeadline(time.Now().Add(writeWait))
			if err := c.ws.WriteMessage(websocket.TextMessage, msg); err != nil {
				return
			}
		case <-ticker.C:
			_ = c.ws.SetWriteDeadline(time.Now().Add(writeWriteDeadline))
			if err := c.ws.WriteMessage(websocket.PingMessage, nil); err != nil {
				return
			}
		}
	}
}

const writeWriteDeadline = writeWait

type DeviceConn struct {
	wsConn
	hub        *Hub
	DeviceID   string
	DeviceName string
}

type PluginConn struct {
	wsConn
	hub *Hub
}

type pendingRequest struct {
	deviceID string
	reason   string
	ch       chan *Report
	errCh    chan error
	created  time.Time
}

// ---- hub ----

// Hub tracks live device connections, plugin subscribers and in-flight
// request_report commands. Lock order: never acquire the store lock while
// holding the hub lock for store writes (store methods are called after
// releasing or without hub lock held); store never calls back into hub.
type Hub struct {
	cfg   *Config
	store *Store

	mu          sync.RWMutex
	deviceConns map[string]*DeviceConn // registered device connections
	pluginConns map[*PluginConn]struct{}
	pending     map[string]*pendingRequest
	freshLast   map[string]int64 // device_id -> last fresh request (ms)
	measuring   map[string]bool  // device_id -> 是否有在途测量命令
	reportHits  map[string][]int64

	closed atomic.Bool
}

func NewHub(cfg *Config, store *Store) *Hub {
	h := &Hub{
		cfg:         cfg,
		store:       store,
		deviceConns: map[string]*DeviceConn{},
		pluginConns: map[*PluginConn]struct{}{},
		pending:     map[string]*pendingRequest{},
		freshLast:   map[string]int64{},
		measuring:   map[string]bool{},
		reportHits:  map[string][]int64{},
	}
	return h
}

// ---- routing ----

func (h *Hub) RegisterRoutes(mux *http.ServeMux) {
	mux.HandleFunc("/ws/device", h.handleDeviceWS)
	mux.HandleFunc("/ws/plugin", h.handlePluginWS)
}

func (h *Hub) handleDeviceWS(w http.ResponseWriter, r *http.Request) {
	if h.closed.Load() {
		http.Error(w, "server shutting down", http.StatusServiceUnavailable)
		return
	}
	if !deviceTokenValid(h.cfg, bearerToken(r)) {
		h.logWSAuthFail("设备", r)
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	up := wsUpgrader
	ws, err := up.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	conn := &DeviceConn{wsConn: wsConn{ws: ws, send: make(chan []byte, sendChanSize)}, hub: h}
	// 限制单条消息大小，避免恶意客户端用超大帧耗尽内存（与 HTTP 上报上限一致）
	ws.SetReadLimit(maxMsgSize)

	// The first message must be a valid register within 10s.
	_ = ws.SetReadDeadline(time.Now().Add(10 * time.Second))
	var msg deviceMsg
	if err := ws.ReadJSON(&msg); err != nil || msg.Type != "register" {
		log.Printf("[ws] 设备首条消息不是 register，关闭连接 ip=%s err=%v", remoteIP(r), err)
		_ = ws.Close()
		return
	}
	deviceID, deviceName, model := normalizeDevice(msg.DeviceID, msg.DeviceName, msg.Model)
	if deviceID == "" {
		log.Printf("[ws] 设备 register 缺少 device_id，关闭连接 ip=%s", remoteIP(r))
		_ = ws.Close()
		return
	}
	conn.DeviceID = deviceID
	conn.DeviceName = deviceName

	h.registerDevice(conn, model, remoteIP(r), msg.AppVersion)
	// acknowledge registration so the device can start reporting
	h.reply(conn, &deviceMsg{Type: "register_ok", Timestamp: nowMs()})

	go conn.writePump(func() { h.unregisterDevice(conn) })

	// reset deadline for the long-lived loop
	_ = ws.SetReadDeadline(time.Now().Add(pongWait))
	ws.SetPongHandler(func(string) error { return ws.SetReadDeadline(time.Now().Add(pongWait)) })
	h.deviceReadLoop(conn)
}

func (h *Hub) deviceReadLoop(conn *DeviceConn) {
	ws := conn.ws
	defer conn.Close()
	for {
		_ = ws.SetReadDeadline(time.Now().Add(pongWait))
		var msg deviceMsg
		if err := ws.ReadJSON(&msg); err != nil {
			if !h.closed.Load() && !websocket.IsCloseError(err, websocket.CloseNormalClosure, websocket.CloseGoingAway) {
				log.Printf("[ws] 设备连接断开 device=%s err=%v", maskID(conn.DeviceID), err)
			}
			return
		}
		h.handleDeviceMessage(conn, &msg)
	}
}

func (h *Hub) handleDeviceMessage(conn *DeviceConn, msg *deviceMsg) {
	switch msg.Type {
	case "register":
		// re-register (e.g. after app reconnect with new name)
		deviceID, deviceName, model := normalizeDevice(msg.DeviceID, msg.DeviceName, msg.Model)
		if deviceID == conn.DeviceID {
			if deviceName != conn.DeviceName {
				log.Printf("[ws] 设备重新注册 device=%s id=%s（名称变更 -> %q）",
					conn.DeviceName, maskID(conn.DeviceID), deviceName)
			}
			conn.DeviceName = deviceName
			h.store.UpsertFromRegister(deviceID, deviceName, model)
			h.reply(conn, &deviceMsg{Type: "register_ok", Timestamp: nowMs()})
			if v := h.viewForBroadcast(deviceID); v != nil {
				h.broadcast("device_online", map[string]any{"device": v}, nil)
			}
		}
	case "heartbeat":
		h.store.TouchHeartbeat(conn.DeviceID)
	case "report":
		h.handleReport(conn, msg)
	case "measure_error":
		if msg.DeviceID != "" && msg.DeviceID != conn.DeviceID {
			return
		}
		h.mu.RLock()
		p := h.pending[msg.RequestID]
		h.mu.RUnlock()
		if p != nil && p.deviceID == conn.DeviceID && strings.HasPrefix(p.reason, "measure") {
			errMsg := strings.TrimSpace(msg.Error)
			if errMsg == "" {
				errMsg = "设备测量失败"
			}
			select {
			case p.errCh <- errors.New(errMsg):
			default:
			}
		}
	default:
		log.Printf("[ws] 设备 %s 发送未知消息类型 %q，忽略", maskID(conn.DeviceID), msg.Type)
	}
}

func (h *Hub) handleReport(conn *DeviceConn, msg *deviceMsg) {
	if msg.Payload == nil {
		return
	}
	// identity check: a connection may only report for its own device_id
	if msg.DeviceID != "" && msg.DeviceID != conn.DeviceID {
		log.Printf("[ws] 拒绝设备身份不匹配的上报 conn=%s report.device=%s", maskID(conn.DeviceID), maskID(msg.DeviceID))
		return
	}
	if !h.allowReport(conn.DeviceID) {
		log.Printf("[ws] 设备 %s 上报频率超限（>%d/min），本次丢弃", maskID(conn.DeviceID), h.cfg.GetReportRatePerMin())
		return
	}

	rep := &Report{Timestamp: msg.Timestamp, RequestID: msg.RequestID, Payload: *msg.Payload}
	if rep.Timestamp <= 0 || rep.Timestamp > nowMs()+60_000 {
		rep.Timestamp = nowMs()
	}
	if rep.Payload.BatteryLevel < -1 || rep.Payload.BatteryLevel > 100 {
		rep.Payload.BatteryLevel = -1
	}

	// store first (no hub lock held inside store), then resolve pending
	d := h.store.ApplyReport(conn.DeviceID, conn.DeviceName, rep)

	if msg.RequestID != "" {
		h.mu.Lock()
		p := h.pending[msg.RequestID]
		h.mu.Unlock()
		if p != nil && p.deviceID == conn.DeviceID {
			select {
			case p.ch <- rep:
			default:
			}
			log.Printf("[report] 设备 %s 已响应服务端主动要求的上报 request=%s reason=%q（响应耗时 %s）",
				maskID(conn.DeviceID), maskID(msg.RequestID), p.reason, time.Since(p.created).Round(time.Millisecond))
		}
	}

	source := "设备主动/定时上报"
	if msg.RequestID != "" {
		source = "响应服务端主动要求"
	}
	missing := ""
	if m := missingPayloadFields(&rep.Payload); m != "" {
		missing = m
	}
	log.Printf("[report] 设备 %s(%s) %s %s%s",
		d.DeviceName, maskID(d.DeviceID), source, payloadSummary(&rep.Payload), missing)

	if v := h.viewForBroadcast(conn.DeviceID); v != nil {
		h.broadcast("device_update", map[string]any{"device": v, "report": rep}, nil)
	}
}

// registerDevice replaces any previous connection of the same device.
func (h *Hub) registerDevice(conn *DeviceConn, model, ip, appVersion string) {
	h.mu.Lock()
	if old := h.deviceConns[conn.DeviceID]; old != nil {
		go old.Close()
	}
	h.deviceConns[conn.DeviceID] = conn
	h.mu.Unlock()

	d := h.store.UpsertFromRegister(conn.DeviceID, conn.DeviceName, model)
	log.Printf("[ws] 设备已注册 device=%s id=%s ip=%s model=%q app=%s（当前在线 %d 台）",
		d.DeviceName, maskID(conn.DeviceID), ip, model, appVersion, h.OnlineCount())
	if v := h.viewForBroadcast(conn.DeviceID); v != nil {
		h.broadcast("device_online", map[string]any{"device": v}, nil)
	}
}

func (h *Hub) unregisterDevice(conn *DeviceConn) {
	h.mu.Lock()
	if h.deviceConns[conn.DeviceID] == conn {
		delete(h.deviceConns, conn.DeviceID)
	} else {
		h.mu.Unlock()
		return
	}
	h.mu.Unlock()
	log.Printf("[ws] 设备离线 device=%s id=%s（当前在线 %d 台）",
		conn.DeviceName, maskID(conn.DeviceID), h.OnlineCount())
	payload := map[string]any{"device_id": conn.DeviceID, "device_name": conn.DeviceName}
	if v := h.viewForBroadcast(conn.DeviceID); v != nil {
		// 设备刚被移出 deviceConns，viewForBroadcast 里 FillOnline 会把 online 置 false
		payload["device"] = v
	}
	h.broadcast("device_offline", payload, &conn.wsConn)
}

// ---- plugin connections ----

// logWSAuthFail 记录 WebSocket 握手鉴权失败。
// 设备与插件拿着过期 Token 会持续重连握手，不限流会逐条刷屏；
// 这里与 HTTP 接口共用同一个限流器，同一分钟内只记一条并汇总失败次数。
func (h *Hub) logWSAuthFail(kind string, r *http.Request) {
	ip := remoteIP(r)
	key := "ws|" + kind + "|" + ip
	if ok, count := authFailLog.shouldLog(key); ok {
		if count > 1 {
			log.Printf("[ws] %s连接鉴权失败 ip=%s（过去一分钟失败 %d 次，Token 不匹配）", kind, ip, count)
		} else {
			log.Printf("[ws] %s连接鉴权失败 ip=%s（Token 不匹配）", kind, ip)
		}
	}
}

func (h *Hub) handlePluginWS(w http.ResponseWriter, r *http.Request) {
	if h.closed.Load() {
		http.Error(w, "server shutting down", http.StatusServiceUnavailable)
		return
	}
	if !pluginTokenValid(h.cfg, bearerToken(r)) {
		h.logWSAuthFail("插件", r)
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	up := wsUpgrader
	ws, err := up.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	conn := &PluginConn{wsConn: wsConn{ws: ws, send: make(chan []byte, sendChanSize)}, hub: h}
	ws.SetReadLimit(maxMsgSize)

	h.mu.Lock()
	h.pluginConns[conn] = struct{}{}
	h.mu.Unlock()
	log.Printf("[ws] 插件已连接 ip=%s（当前 %d 个插件连接）", remoteIP(r), h.PluginCount())

	go conn.writePump(func() {
		h.mu.Lock()
		delete(h.pluginConns, conn)
		n := len(h.pluginConns)
		h.mu.Unlock()
		log.Printf("[ws] 插件连接断开（剩余 %d 个）", n)
	})

	// send a hello with the current device list（带实时 online，否则插件首次订阅会把在线设备误存为离线）。
	// 即使列表为空也要发：插件用 hello 覆盖本地缓存，否则设备全部移除后旧条目会一直留在列表里。
	views := h.store.ListDevices()
	h.FillOnline(views)
	data := mustJSON(map[string]any{"type": "hello", "data": map[string]any{"devices": views}, "ts": nowMs()})
	conn.trySend(data)

	_ = ws.SetReadDeadline(time.Now().Add(pongWait))
	ws.SetPongHandler(func(string) error { return ws.SetReadDeadline(time.Now().Add(pongWait)) })
	for {
		_ = ws.SetReadDeadline(time.Now().Add(pongWait))
		if _, _, err := ws.ReadMessage(); err != nil {
			return
		}
		// plugin -> server messages are not required today; ignore payload
	}
}

// ---- broadcasts ----

// broadcast sends an event to all plugin connections (excluding optionally one).
func (h *Hub) broadcast(event string, payload any, exclude *wsConn) {
	if h.closed.Load() {
		return
	}
	data, err := json.Marshal(map[string]any{"type": event, "data": payload, "ts": nowMs()})
	if err != nil {
		return
	}
	h.mu.RLock()
	conns := make([]*wsConn, 0, len(h.pluginConns))
	for p := range h.pluginConns {
		conns = append(conns, &p.wsConn)
	}
	h.mu.RUnlock()
	sent := 0
	for _, c := range conns {
		if c == exclude {
			continue
		}
		if c.trySend(data) {
			sent++
		}
	}
	// device_update 每台设备每分钟都会产生一次，打日志会把有用的行全刷掉；
	// 其余低频事件（上下线、移除）照常记录
	if sent > 0 && event != "device_update" {
		log.Printf("[ws] 已向 %d 个插件连接广播 %s", sent, event)
	}
}

// ---- request_report ----

var (
	ErrDeviceOffline = errors.New("设备离线")
	ErrCooldown      = errors.New("按需上报冷却中")
)

// RequestReport sends a request_report to the device and waits for the
// matching fresh report. Rate limiting: one in-flight on-demand request per
// device, plus a per-device cooldown.
func (h *Hub) RequestReport(deviceID, reason string, timeout time.Duration) (*Report, error) {
	if h.closed.Load() {
		return nil, ErrDeviceOffline
	}

	h.mu.Lock()
	conn := h.deviceConns[deviceID]
	if conn == nil {
		h.mu.Unlock()
		log.Printf("[fresh] 设备 %s 离线，无法下发 request_report", deviceID)
		return nil, ErrDeviceOffline
	}
	now := nowMs()
	cooldown := h.cfg.GetFreshCooldownMs()
	if last := h.freshLast[deviceID]; now-last < int64(cooldown) {
		h.mu.Unlock()
		log.Printf("[fresh] 设备 %s 冷却中（距上次 %dms < %dms），跳过下发", deviceID, now-last, cooldown)
		return nil, fmt.Errorf("%w，请稍后再试", ErrCooldown)
	}
	h.freshLast[deviceID] = now

	requestID := newRequestID()
	p := &pendingRequest{deviceID: deviceID, reason: reason, ch: make(chan *Report, 1), created: time.Now()}
	h.pending[requestID] = p
	sent := conn.trySend(mustJSON(&deviceMsg{
		Type:      "request_report",
		RequestID: requestID,
		Reason:    reason,
		Timestamp: now,
	}))
	if !sent {
		delete(h.pending, requestID)
		// 下发失败不该占用冷却时间，否则用户重试会被「冷却中」挡住
		delete(h.freshLast, deviceID)
		h.mu.Unlock()
		log.Printf("[fresh] request_report 下发失败（连接不可用）device=%s request=%s", deviceID, maskID(requestID))
		return nil, ErrDeviceOffline
	}
	h.mu.Unlock()

	log.Printf("[fresh] 已向设备 %s 下发 request_report request=%s reason=%q 等待=%s",
		deviceID, maskID(requestID), reason, timeout)

	timer := time.NewTimer(timeout)
	defer timer.Stop()
	defer func() {
		h.mu.Lock()
		delete(h.pending, requestID)
		h.mu.Unlock()
	}()

	select {
	case rep := <-p.ch:
		return rep, nil
	case <-timer.C:
		log.Printf("[fresh] 等待设备 %s 新鲜上报超时（%s），将降级返回缓存", deviceID, timeout)
		return nil, fmt.Errorf("设备在 %s 内未响应按需上报", timeout)
	}
}

// ---- request_measure ----

// MeasureKinds 设备端支持的测量项：key 为命令值，value 为展示名。
var MeasureKinds = map[string]string{
	"heart_rate":     "心率",
	"blood_pressure": "血压",
	"spo2":           "血氧",
}

// RequestMeasure 下发测量命令并等待设备测量完成后带回 request_id 的上报。
// 不复用按需上报冷却（测量本身耗时可达两分钟），但同一设备同一时刻只允许一个在途测量。
func (h *Hub) RequestMeasure(deviceID, kind string, timeout time.Duration) (*Report, error) {
	if _, ok := MeasureKinds[kind]; !ok {
		return nil, fmt.Errorf("不支持的测量项：%s", kind)
	}
	if h.closed.Load() {
		return nil, ErrDeviceOffline
	}

	h.mu.Lock()
	conn := h.deviceConns[deviceID]
	if conn == nil {
		h.mu.Unlock()
		log.Printf("[measure] 设备 %s 离线，无法下发 request_measure", deviceID)
		return nil, ErrDeviceOffline
	}
	if h.measuring[deviceID] {
		h.mu.Unlock()
		return nil, errors.New("该设备已有测量在进行中，请等结果返回后再试")
	}
	h.measuring[deviceID] = true

	requestID := newRequestID()
	p := &pendingRequest{deviceID: deviceID, reason: "measure " + kind, ch: make(chan *Report, 1), errCh: make(chan error, 1), created: time.Now()}
	h.pending[requestID] = p
	sent := conn.trySend(mustJSON(&deviceMsg{
		Type:      "request_measure",
		RequestID: requestID,
		Measure:   kind,
		Timestamp: nowMs(),
	}))
	if !sent {
		delete(h.pending, requestID)
		delete(h.measuring, deviceID)
		h.mu.Unlock()
		log.Printf("[measure] request_measure 下发失败（连接不可用）device=%s request=%s", deviceID, maskID(requestID))
		return nil, ErrDeviceOffline
	}
	h.mu.Unlock()

	log.Printf("[measure] 已向设备 %s 下发 request_measure（%s）request=%s 等待=%s",
		deviceID, kind, maskID(requestID), timeout)

	timer := time.NewTimer(timeout)
	defer timer.Stop()
	defer func() {
		h.mu.Lock()
		delete(h.pending, requestID)
		delete(h.measuring, deviceID)
		h.mu.Unlock()
	}()

	select {
	case rep := <-p.ch:
		return rep, nil
	case err := <-p.errCh:
		return nil, err
	case <-timer.C:
		log.Printf("[measure] 等待设备 %s 测量结果超时（%s）", deviceID, timeout)
		return nil, fmt.Errorf("设备在 %s 内未完成测量并上报（手表未连接或测量失败）", timeout)
	}
}

// pruneGhostState 清理已不在存储里的设备残留的限流/冷却/测量标记，
// 避免设备被移除或按保留策略过期后，这些 map 里的条目一直留着。
func (h *Hub) pruneGhostState() {
	h.mu.RLock()
	ids := make([]string, 0, len(h.reportHits)+len(h.freshLast)+len(h.measuring))
	for id := range h.reportHits {
		ids = append(ids, id)
	}
	for id := range h.freshLast {
		ids = append(ids, id)
	}
	for id := range h.measuring {
		ids = append(ids, id)
	}
	h.mu.RUnlock()
	if len(ids) == 0 {
		return
	}
	// 先在锁外查存储，避免 hub 锁与 store 锁嵌套
	gone := make([]string, 0, len(ids))
	for _, id := range ids {
		if h.store.GetDeviceByID(id) == nil {
			gone = append(gone, id)
		}
	}
	if len(gone) == 0 {
		return
	}
	h.mu.Lock()
	for _, id := range gone {
		if h.store.GetDeviceByID(id) == nil { // 双重检查：期间可能又上报复活
			delete(h.reportHits, id)
			delete(h.freshLast, id)
			delete(h.measuring, id)
		}
	}
	h.mu.Unlock()
	log.Printf("[hub] 已清理 %d 台已移除设备的限流/冷却残留", len(gone))
}

// ---- helpers ----

func (h *Hub) reply(conn *DeviceConn, msg *deviceMsg) {
	conn.trySend(mustJSON(msg))
}

func (h *Hub) allowReport(deviceID string) bool {
	limit := h.cfg.GetReportRatePerMin()
	if limit <= 0 {
		return true
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	now := nowMs()
	hits := h.reportHits[deviceID]
	kept := hits[:0]
	for _, t := range hits {
		if now-t < 60_000 {
			kept = append(kept, t)
		}
	}
	hits = kept
	if len(hits) >= limit {
		h.reportHits[deviceID] = hits
		return false
	}
	h.reportHits[deviceID] = append(hits, now)
	return true
}

func (h *Hub) FillOnline(views []*DeviceView) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for _, v := range views {
		_, v.Online = h.deviceConns[v.DeviceID]
	}
}

// viewForBroadcast 返回带实时 online 标志的设备视图，供广播给插件端。
// 广播载荷里带正确的 online，插件端缓存的设备在线状态才与服务端实时一致，
// 否则（此前直接广播 *Device，无 online 字段）设备明明在线，插件列表却显示离线。
func (h *Hub) viewForBroadcast(deviceID string) *DeviceView {
	d := h.store.GetDeviceByID(deviceID)
	if d == nil {
		return nil
	}
	v := &DeviceView{Device: *d}
	h.FillOnline([]*DeviceView{v})
	return v
}

// DropDevice 断开指定设备的在线连接、清理待处理请求，并通知插件把它从列表移除。
// 供管理端“移除/删除设备”使用；隐藏设备后插件缓存需要同步删掉该条目。
func (h *Hub) DropDevice(deviceID string) {
	h.mu.Lock()
	conn := h.deviceConns[deviceID]
	delete(h.deviceConns, deviceID)
	for id, p := range h.pending {
		if p.deviceID == deviceID {
			delete(h.pending, id)
		}
	}
	// 一并清掉该设备的在途测量标记、按需上报冷却与限流计数，避免删除后
	// 同 ID 重连被残留的 measuring 标记误判为"已有测量在进行中"。
	delete(h.measuring, deviceID)
	delete(h.freshLast, deviceID)
	delete(h.reportHits, deviceID)
	h.mu.Unlock()
	if conn != nil {
		conn.Close()
	}
	h.broadcast("device_removed", map[string]any{"device_id": deviceID}, nil)
}

func (h *Hub) IsDeviceOnline(deviceID string) bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	_, ok := h.deviceConns[deviceID]
	return ok
}

func (h *Hub) OnlineCount() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.deviceConns)
}

func (h *Hub) PluginCount() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.pluginConns)
}

// HeartbeatLoop logs a periodic liveness line and prunes stale pending
// requests (defensive; timeouts are handled per-request).
func (h *Hub) HeartbeatLoop() {
	t := time.NewTicker(60 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-t.C:
			h.mu.Lock()
			stale := 0
			for id, p := range h.pending {
				if time.Since(p.created) > 4*time.Minute {
					delete(h.pending, id)
					stale++
				}
			}
			h.mu.Unlock()
			h.pruneGhostState()
			online := h.OnlineCount()
			onlineDevices.Store(int64(online))
			log.Printf("[hub] 心跳 在线设备=%d 插件连接=%d 待处理按需请求=%d(清理陈旧=%d)",
				online, h.PluginCount(), len(h.pending), stale)
		}
	}
}

func (h *Hub) Close() {
	h.closed.Store(true)
	h.mu.Lock()
	conns := make([]*wsConn, 0, len(h.deviceConns)+len(h.pluginConns))
	for _, d := range h.deviceConns {
		conns = append(conns, &d.wsConn)
	}
	for p := range h.pluginConns {
		conns = append(conns, &p.wsConn)
	}
	h.deviceConns = map[string]*DeviceConn{}
	h.pluginConns = map[*PluginConn]struct{}{}
	h.mu.Unlock()
	for _, c := range conns {
		c.Close()
	}
}

// ---- small utils ----

func normalizeDevice(id, name, model string) (string, string, string) {
	id = trimClamp(id, 64)
	name = trimClamp(name, 64)
	model = trimClamp(model, 64)
	if name == "" {
		name = "未命名设备"
	}
	return id, name, model
}

func trimClamp(s string, n int) string {
	s = strings.TrimSpace(s)
	if len(s) > n {
		r := []rune(s)
		if len(r) > n {
			s = string(r[:n])
		}
	}
	return s
}

func newRequestID() string {
	buf := make([]byte, 16)
	if _, err := rand.Read(buf); err != nil {
		return fmt.Sprintf("req-%d-%d", nowMs(), timeNowUnixNano()%1_000_000)
	}
	return hex.EncodeToString(buf)
}

func maskID(id string) string {
	if len(id) <= 8 {
		return id
	}
	return id[:6] + "..." + id[len(id)-4:]
}

func mustJSON(v any) []byte {
	data, err := json.Marshal(v)
	if err != nil {
		return []byte(`{"type":"error"}`)
	}
	return data
}
