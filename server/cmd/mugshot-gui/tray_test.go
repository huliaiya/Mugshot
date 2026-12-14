package main

import (
	"net"
	"path/filepath"
	"testing"
	"time"

	"github.com/godbus/dbus/v5"
)

func TestDBusReachableWithBrokenAddress(t *testing.T) {
	// 指向一个不存在的 socket，模拟 DBus 会话总线失效。
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=/tmp/opencode/definitely-missing-dbus-socket")

	if dbusReachable() {
		t.Fatal("会话总线不可达时 dbusReachable 应返回 false")
	}
}

func TestDBusReachableWithRealBus(t *testing.T) {
	conn, err := dbus.SessionBusPrivate()
	if err != nil || conn == nil {
		t.Skip("当前环境没有 DBus 会话总线，跳过")
	}
	conn.Close()

	if !dbusReachable() {
		t.Fatal("会话总线可达时 dbusReachable 应返回 true")
	}
}

func TestTrayAvailableNeverPanics(t *testing.T) {
	// 无论环境如何，trayAvailable 都只返回布尔值，不允许 panic。
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=/tmp/opencode/definitely-missing-dbus-socket")
	if trayAvailable() {
		t.Fatal("会话总线不可达时 trayAvailable 应返回 false")
	}
}

func TestTrayHostHealthyBrokenBus(t *testing.T) {
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=/tmp/opencode/definitely-missing-dbus-socket")
	if trayHostHealthy() {
		t.Fatal("会话总线不可达时 trayHostHealthy 应返回 false")
	}
}

// 会话总线地址指向一个"能连上但永不回应"的 socket：探测必须在超时内返回 false，
// 不能把启动线程挂死（这正是界面弹出"无响应"的根因）。
func TestTrayHostHealthySilentBusTimesOut(t *testing.T) {
	dir := t.TempDir()
	sock := filepath.Join(dir, "silent.sock")
	ln, err := net.Listen("unix", sock)
	if err != nil {
		t.Skipf("无法创建 unix socket：%v", err)
	}
	defer ln.Close()
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path="+sock)

	done := make(chan bool, 1)
	go func() { done <- trayHostHealthy() }()

	select {
	case ok := <-done:
		if ok {
			t.Fatal("宿主不作声时应返回 false")
		}
	case <-time.After(trayProbeTimeout + 2*time.Second):
		t.Fatal("探测超时未返回：同步 DBus 调用会卡住界面线程")
	}
}
