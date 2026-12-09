package main

import (
	_ "embed"
	"net/http"
)

//go:embed webui/index.html
var webUIIndex []byte

// registerWebUI 挂载毛玻璃风格的 Web 管理面板（Mugshot UI）到 /ui/，
// 根路径自动跳转到面板。面板以令牌鉴权访问 /devices、/admin/config 等接口。
//
// enabled=false（默认）时不暴露任何网页入口：管理只走 Mugshot 管理端 App 与桌面 GUI。
func registerWebUI(mux *http.ServeMux, enabled bool) {
	notFound := func(w http.ResponseWriter, r *http.Request) {
		http.NotFound(w, r)
	}
	if !enabled {
		mux.HandleFunc("/ui", notFound)
		mux.HandleFunc("/ui/", notFound)
		mux.HandleFunc("/", notFound)
		return
	}

	// /ui → /ui/
	mux.HandleFunc("/ui", func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "/ui/", http.StatusMovedPermanently)
	})

	// /ui/ 及其任意子路径都返回面板（单页应用，避免 404 闪烁）
	mux.HandleFunc("/ui/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache")
		_, _ = w.Write(webUIIndex)
	})

	// 根路径跳到面板（仅精确匹配 "/"，不影响 /health 等已注册路由）
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" {
			http.Redirect(w, r, "/ui/", http.StatusFound)
			return
		}
		http.NotFound(w, r)
	})
}

// withCORS 允许任意来源携带 Authorization 头访问 API。
// 这样把 Mugshot UI 的 HTML 存到本地双击打开时，也能连接远程服务器改配置。
// 令牌由用户显式填入、不走 Cookie，因此不存在 CSRF 风险。
func withCORS(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
		w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type")
		w.Header().Set("Access-Control-Max-Age", "86400")
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}
