//go:build linux

package main

// 窗口最小化 / 最大化：Fyne 自身不暴露这两个能力，标题栏按钮完全由窗口管理器决定，
// 部分桌面环境（尤其精简 WM）只给一个关闭按钮。这里直接走 Xlib 找到自己的窗口，
// 用标准协议请求最小化（XIconifyWindow）与最大化（_NET_WM_STATE 切换），
// 因此界面上自带的窗口控制按钮在任何桌面环境下都可用。

/*
#cgo LDFLAGS: -lX11
#include <stdlib.h>
#include <string.h>
#include <X11/Xlib.h>
#include <X11/Xatom.h>
#include <X11/Xutil.h>

static long mugshot_window_pid(Display *dpy, Window w) {
	Atom pidAtom = XInternAtom(dpy, "_NET_WM_PID", False);
	Atom type = 0;
	int fmt = 0;
	unsigned long items = 0, after = 0;
	unsigned char *prop = NULL;
	long pid = 0;
	if (XGetWindowProperty(dpy, w, pidAtom, 0, 1, False, XA_CARDINAL,
			&type, &fmt, &items, &after, &prop) == Success && prop) {
		if (items > 0 && fmt == 32) {
			pid = (long)(*(unsigned int *)prop);
		}
		XFree(prop);
	}
	return pid;
}

static int mugshot_name_matches(Display *dpy, Window w, const char *title) {
	char *name = NULL;
	if (XFetchName(dpy, w, &name) && name) {
		int ok = strcmp(name, title) == 0;
		XFree(name);
		if (ok) {
			return 1;
		}
	}
	Atom netName = XInternAtom(dpy, "_NET_WM_NAME", False);
	Atom utf8 = XInternAtom(dpy, "UTF8_STRING", False);
	Atom type = 0;
	int fmt = 0;
	unsigned long items = 0, after = 0;
	unsigned char *prop = NULL;
	int ok = 0;
	if (XGetWindowProperty(dpy, w, netName, 0, 1024, False, utf8,
			&type, &fmt, &items, &after, &prop) == Success && prop) {
		if (items == strlen(title) && strncmp((const char *)prop, title, items) == 0) {
			ok = 1;
		}
		XFree(prop);
	}
	return ok;
}

static Window mugshot_find_window(Display *dpy, Window root, const char *title, long pid, int depth) {
	if (depth > 3) {
		return 0;
	}
	Window rootRet = 0, parentRet = 0;
	Window *children = NULL;
	unsigned int n = 0;
	if (!XQueryTree(dpy, root, &rootRet, &parentRet, &children, &n)) {
		return 0;
	}
	Window found = 0;
	for (unsigned int i = 0; i < n && !found; i++) {
		Window w = children[i];
		if (mugshot_name_matches(dpy, w, title)) {
			long wpid = mugshot_window_pid(dpy, w);
			if (pid <= 0 || wpid == 0 || wpid == pid) {
				found = w;
				break;
			}
		}
		found = mugshot_find_window(dpy, w, title, pid, depth + 1);
	}
	if (children) {
		XFree(children);
	}
	return found;
}

static int mugshot_iconify(const char *title, long pid) {
	Display *dpy = XOpenDisplay(NULL);
	if (!dpy) {
		return -1;
	}
	Window w = mugshot_find_window(dpy, DefaultRootWindow(dpy), title, pid, 0);
	int rc = -2;
	if (w) {
		XIconifyWindow(dpy, w, DefaultScreen(dpy));
		XFlush(dpy);
		rc = 0;
	}
	XCloseDisplay(dpy);
	return rc;
}

static int mugshot_toggle_maximize(const char *title, long pid) {
	Display *dpy = XOpenDisplay(NULL);
	if (!dpy) {
		return -1;
	}
	Window w = mugshot_find_window(dpy, DefaultRootWindow(dpy), title, pid, 0);
	int rc = -2;
	if (w) {
		XEvent ev;
		memset(&ev, 0, sizeof(ev));
		ev.xclient.type = ClientMessage;
		ev.xclient.window = w;
		ev.xclient.message_type = XInternAtom(dpy, "_NET_WM_STATE", False);
		ev.xclient.format = 32;
		ev.xclient.data.l[0] = 2; // 2 = 切换
		ev.xclient.data.l[1] = XInternAtom(dpy, "_NET_WM_STATE_MAXIMIZED_VERT", False);
		ev.xclient.data.l[2] = XInternAtom(dpy, "_NET_WM_STATE_MAXIMIZED_HORZ", False);
		XSendEvent(dpy, DefaultRootWindow(dpy), False,
			SubstructureRedirectMask | SubstructureNotifyMask, &ev);
		XFlush(dpy);
		rc = 0;
	}
	XCloseDisplay(dpy);
	return rc;
}

static int mugshot_display_available(void) {
	Display *dpy = XOpenDisplay(NULL);
	if (!dpy) {
		return 0;
	}
	XCloseDisplay(dpy);
	return 1;
}
*/
import "C"

import (
	"errors"
	"os"
	"unsafe"
)

// windowTitle 与 main.go 里创建的窗口标题一致，用于在 X 树里定位自己的窗口。
// 必须保持 ASCII：GLFW 会把标题同时写进 WM_NAME（XA_STRING），中文 UTF-8 字节
// 塞进 XA_STRING 被桌面环境按 Latin1 读取时会变成乱码（æåç…），因此窗口标题
// 不使用中文；中文展示名只出现在应用内部文案、托盘与通知里。
const windowTitle = "Mugshot Server"

func windowControlsSupported() bool {
	return C.mugshot_display_available() != 0
}

func windowMinimize() error {
	title := C.CString(windowTitle)
	defer C.free(unsafe.Pointer(title))
	return windowResult(int(C.mugshot_iconify(title, C.long(os.Getpid()))))
}

func windowToggleMaximize() error {
	title := C.CString(windowTitle)
	defer C.free(unsafe.Pointer(title))
	return windowResult(int(C.mugshot_toggle_maximize(title, C.long(os.Getpid()))))
}

func windowResult(rc int) error {
	switch rc {
	case 0:
		return nil
	case -1:
		return errors.New("当前会话没有 X11 显示（Wayland 下无法控制窗口）")
	default:
		return errors.New("未找到 Mugshot 窗口")
	}
}
