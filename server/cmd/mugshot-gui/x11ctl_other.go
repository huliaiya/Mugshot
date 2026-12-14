//go:build !linux

package main

import "errors"

const windowTitle = "Mugshot Server"

// 非 Linux 平台的窗口控制由系统标题栏提供，这里只保留接口占位。
func windowControlsSupported() bool { return false }

// systemWindowControls 在非 Linux 平台恒为 true：窗口按钮由系统标题栏提供。
func systemWindowControls() bool { return true }

func windowMinimize() error {
	return errors.New("当前平台请使用系统标题栏的窗口按钮")
}

func windowToggleMaximize() error {
	return errors.New("当前平台请使用系统标题栏的窗口按钮")
}
