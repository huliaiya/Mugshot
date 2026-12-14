package main

// 本机服务端"连不上"时的自愈：端口被改过、或服务端仍在旧端口运行时，
// 界面不该一直卡在 connection refused。这里列出本机监听端口并逐个探测
// /health，找出真正在跑的 mugshot-server，把连接地址改回它实际监听的端口。

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os/exec"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// parseSSListen 解析 `ss -ltnH` 的输出，取本地监听端口。
func parseSSListen(out string) []string {
	// ss -ltnH: STATE RECV-Q SEND-Q LOCAL PEER
	var ports []string
	for _, line := range strings.Split(out, "\n") {
		if f := strings.Fields(line); len(f) >= 4 {
			ports = appendPort(ports, f[3])
		}
	}
	return ports
}

// parseNetstatListen 解析 `netstat -ltn` 的输出，取本地监听端口。
func parseNetstatListen(out string) []string {
	// netstat -ltn: Proto Recv-Q Send-Q Local Foreign State
	var ports []string
	for _, line := range strings.Split(out, "\n") {
		f := strings.Fields(line)
		if len(f) >= 4 && strings.HasPrefix(f[0], "tcp") {
			ports = appendPort(ports, f[3])
		}
	}
	return ports
}

// appendPort 从 "host:port" 形式的地址里取出端口并去重追加。
func appendPort(ports []string, addr string) []string {
	port := ""
	if _, p, err := net.SplitHostPort(addr); err == nil {
		port = p
	} else if i := strings.LastIndex(addr, ":"); i >= 0 {
		port = addr[i+1:]
	}
	if port == "" || port == "0" {
		return ports
	}
	if _, err := strconv.Atoi(port); err != nil {
		return ports
	}
	for _, p := range ports {
		if p == port {
			return ports
		}
	}
	return append(ports, port)
}

// localListenPorts 列出本机正在监听的 TCP 端口（优先 ss，回退 netstat）。
func localListenPorts() []string {
	var ports []string
	if out, err := exec.Command("ss", "-ltnH").Output(); err == nil {
		ports = parseSSListen(string(out))
	} else if out, err := exec.Command("netstat", "-ltn").Output(); err == nil {
		ports = parseNetstatListen(string(out))
	}
	sort.Strings(ports)
	return ports
}

// probeServer 判断某个地址上是否是 mugshot-server（/health 返回 ok）。
func probeServer(base string) bool {
	hc := &http.Client{Timeout: 700 * time.Millisecond}
	resp, err := hc.Get(strings.TrimRight(base, "/") + "/health")
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return false
	}
	var h healthResp
	if json.NewDecoder(io.LimitReader(resp.Body, 1<<16)).Decode(&h) != nil {
		return false
	}
	return h.OK
}

// discoverServerURL 找出本机实际在跑的 mugshot-server 地址，找不到返回空串。
func discoverServerURL() string {
	ports := localListenPorts()
	if len(ports) > 128 {
		ports = ports[:128]
	}
	var (
		wg    sync.WaitGroup
		mu    sync.Mutex
		found string
	)
	for _, p := range ports {
		wg.Add(1)
		go func(port string) {
			defer wg.Done()
			base := "http://127.0.0.1:" + port
			if !probeServer(base) {
				return
			}
			mu.Lock()
			if found == "" {
				found = base
			}
			mu.Unlock()
		}(p)
	}
	wg.Wait()
	return found
}

// 服务状态的缓存快照。systemctl is-active 最长会卡满 3 秒超时，
// 在界面线程里直接调用（离线时每 2 秒一次）足以把窗口拖成"无响应"；
// 因此改为后台定时采集，界面只读缓存。
var (
	svcStateVal atomic.Value // string
	svcStateOK  atomic.Bool
)

// serviceStateCached 返回后台采集到的 systemctl 状态；ok=false 表示还没采到，
// 调用方应保持现有界面不变，等下一轮刷新。
func serviceStateCached() (string, bool) {
	if !svcStateOK.Load() {
		return "", false
	}
	s, _ := svcStateVal.Load().(string)
	return s, true
}

// refreshServiceStateCache 采集一次服务状态并写入缓存（只在后台 goroutine 调用）。
func refreshServiceStateCache() {
	svcStateVal.Store(serviceState())
	svcStateOK.Store(true)
}

// serviceState 返回 systemctl is-active 的结果（active/inactive/failed…），
// systemctl 不可用时返回空串。
func serviceState() string {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "systemctl", "is-active", "mugshot-server").Output()
	s := strings.TrimSpace(string(out))
	if err != nil && s == "" {
		return ""
	}
	return s
}
