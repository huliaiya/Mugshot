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

// mugshot_is_normal_visible 判断窗口是不是"看得见的普通窗口"：
// 已映射、且 _NET_WM_WINDOW_TYPE 为 NORMAL（未声明类型的按普通窗口处理）。
// Fyne 启动托盘时会额外创建一个隐藏的 SystrayMonitor 窗口，同名进程里有多个
// 顶层窗口，必须只挑真正显示的那个，否则最小化/最大化会作用到看不见的窗口上，
// 用户点了按钮毫无反应。
static int mugshot_is_normal_visible(Display *dpy, Window w) {
	XWindowAttributes attrs;
	if (XGetWindowAttributes(dpy, w, &attrs) == 0) {
		return 0;
	}
	if (attrs.map_state != IsViewable) {
		return 0;
	}
	Atom typeAtom = XInternAtom(dpy, "_NET_WM_WINDOW_TYPE", False);
	Atom normalAtom = XInternAtom(dpy, "_NET_WM_WINDOW_TYPE_NORMAL", False);
	Atom type = 0;
	int fmt = 0;
	unsigned long items = 0, after = 0;
	unsigned char *prop = NULL;
	int ok = 1;
	if (XGetWindowProperty(dpy, w, typeAtom, 0, 8, False, XA_ATOM,
			&type, &fmt, &items, &after, &prop) == Success && prop) {
		ok = 0;
		Atom *list = (Atom *)prop;
		for (unsigned long i = 0; i < items; i++) {
			if (list[i] == normalAtom) {
				ok = 1;
				break;
			}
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
		if (mugshot_name_matches(dpy, w, title) && mugshot_is_normal_visible(dpy, w)) {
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

// mugshot_has_system_controls 读 _NET_WM_ALLOWED_ACTIONS：窗口管理器允许
// 最小化 + 双向最大化时，说明系统标题栏本来就有这套按钮，软件里不必再画一遍。
// 返回 1=有，0=没有，-1=没有 X11 显示（Wayland 由合成器提供装饰）。
static int mugshot_has_system_controls(const char *title, long pid) {
	Display *dpy = XOpenDisplay(NULL);
	if (!dpy) {
		return -1;
	}
	Window w = mugshot_find_window(dpy, DefaultRootWindow(dpy), title, pid, 0);
	if (!w) {
		XCloseDisplay(dpy);
		return 0;
	}
	Atom allowed = XInternAtom(dpy, "_NET_WM_ALLOWED_ACTIONS", False);
	Atom wantMin = XInternAtom(dpy, "_NET_WM_ACTION_MINIMIZE", False);
	Atom wantMaxH = XInternAtom(dpy, "_NET_WM_ACTION_MAXIMIZE_HORZ", False);
	Atom wantMaxV = XInternAtom(dpy, "_NET_WM_ACTION_MAXIMIZE_VERT", False);
	Atom type = 0;
	int fmt = 0;
	unsigned long items = 0, after = 0;
	unsigned char *prop = NULL;
	int hasMin = 0, hasMaxH = 0, hasMaxV = 0;
	if (XGetWindowProperty(dpy, w, allowed, 0, 64, False, XA_ATOM,
			&type, &fmt, &items, &after, &prop) == Success && prop) {
		Atom *list = (Atom *)prop;
		for (unsigned long i = 0; i < items; i++) {
			if (list[i] == wantMin) hasMin = 1;
			if (list[i] == wantMaxH) hasMaxH = 1;
			if (list[i] == wantMaxV) hasMaxV = 1;
		}
		XFree(prop);
	}
	XCloseDisplay(dpy);
	return (hasMin && hasMaxH && hasMaxV) ? 1 : 0;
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

// systemWindowControls 判断系统标题栏是否已经提供"最小化 + 最大化/还原"按钮。
// 有就不用再在软件里画一套；没有（精简 WM 只给关闭按钮）才保留自绘控制条。
// 没有 X11 显示时按"有"处理：Wayland 下装饰由合成器提供，软件也控制不了。
func systemWindowControls() bool {
	title := C.CString(windowTitle)
	defer C.free(unsafe.Pointer(title))
	switch int(C.mugshot_has_system_controls(title, C.long(os.Getpid()))) {
	case 1:
		return true
	case -1:
		return true
	default:
		return false
	}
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
