package main

import (
	"runtime"
	"time"

	"github.com/godbus/dbus/v5"
)

// trayProbeTimeout 是托盘探测的硬上限：宿主无响应时宁可不用托盘，
// 也不能让注册 StatusNotifierItem 的同步 DBus 调用把界面卡死（"无响应"）。
const trayProbeTimeout = 2 * time.Second

// trayAvailable 报告当前环境能否安全使用系统托盘。
//
// Linux 上的托盘走 DBus（StatusNotifier）。会话总线不可用时，
// fyne.io/systray 会在 nativeStart 里连不上总线而提前返回，
// 内部连接保持为 nil；随后应用退出时 systray 的 nativeEnd 仍会对这个
// 空连接调用 Close，直接触发空指针 panic。
//
// 因此启用托盘前先做一次带超时的探测：会话总线能认证握手，且
// StatusNotifier 宿主在 trayProbeTimeout 内应答（说明后面的注册与
// 菜单下发不会卡住），才启用托盘；否则退回"关窗即退出"。
func trayAvailable() bool {
	if runtime.GOOS != "linux" {
		// 其他平台由系统原生实现托盘，不经过 DBus。
		return true
	}
	return trayHostHealthy()
}

// dbusReachable 判断会话总线是否真的可用。
//
// 先用私有连接探测：它不写入 godbus 的共享连接缓存，
// 因此不受其它代码是否已经连过总线的影响，结果稳定可预期。
// 探测通过后再取一次共享连接，把"已连通的连接"缓存下来，
// systray 稍后取到的就是它，退出时不会因为连接为空而崩溃。
func dbusReachable() bool {
	probe, err := dbus.SessionBusPrivate()
	if err != nil || probe == nil {
		return false
	}
	usable := probe.Connected()
	probe.Close()
	if !usable {
		return false
	}

	shared, err := dbus.SessionBus()
	if err != nil || shared == nil {
		return false
	}
	return shared.Connected()
}

// trayHostHealthy 在 trayProbeTimeout 内确认托盘宿主可用：
// 会话总线能完成认证与握手，且 org.kde.StatusNotifierWatcher 上有宿主注册。
//
// 认证、握手、属性查询全部放在同一个 goroutine 里，整段受同一个超时约束：
// DBus 的同步调用本身没有读超时，socket 连上但对方不作声时会一直等下去，
// 那种情况下只能靠关闭连接把它打断。宿主半死不活时按"不可用"处理，
// 因为注册托盘项同样是同步调用，会把界面拖成"无响应"。
func trayHostHealthy() bool {
	conn, err := dbus.SessionBusPrivate()
	if err != nil || conn == nil {
		return false
	}

	res := make(chan bool, 1)
	go func() {
		if err := conn.Auth(nil); err != nil {
			res <- false
			return
		}
		if err := conn.Hello(); err != nil {
			res <- false
			return
		}
		obj := conn.Object("org.kde.StatusNotifierWatcher", "/StatusNotifierWatcher")
		// Peer.Ping：宿主不在时立刻报错，不会白等超时。
		if err := obj.Call("org.freedesktop.DBus.Peer.Ping", 0).Err; err != nil {
			res <- false
			return
		}
		var registered bool
		if err := obj.Call("org.freedesktop.DBus.Properties.Get", 0,
			"org.kde.StatusNotifierWatcher", "IsStatusNotifierHostRegistered").Store(&registered); err != nil {
			res <- false
			return
		}
		res <- registered
	}()

	select {
	case ok := <-res:
		conn.Close()
		if !ok {
			return false
		}
		// 探测通过后再取一次共享连接，把"已连通的连接"缓存给 systray，
		// 保证它退出时关闭的是一条真实连接而不是 nil。
		shared, err := dbus.SessionBus()
		if err != nil || shared == nil {
			return false
		}
		return shared.Connected()
	case <-time.After(trayProbeTimeout):
		conn.Close() // 关闭连接会打断卡住的同步调用
		return false
	}
}
