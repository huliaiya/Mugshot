package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestLogRingWriteAndLines(t *testing.T) {
	r := newLogRing(3)
	_, _ = r.Write([]byte("a\nb\n"))
	// 半行分两次写入也要拼成一行
	_, _ = r.Write([]byte("cd"))
	_, _ = r.Write([]byte("e\nf\n"))

	got := r.Lines(0)
	// 环形缓冲上限 3 行：最早的 "a" 被挤掉
	want := []string{"b", "cde", "f"}
	if len(got) != len(want) {
		t.Fatalf("Lines = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("Lines = %v, want %v", got, want)
		}
	}
	if n := len(r.Lines(1)); n != 1 {
		t.Fatalf("Lines(1) 返回 %d 行", n)
	}
	if n := len(r.Lines(100)); n != 3 {
		t.Fatalf("Lines(100) 返回 %d 行", n)
	}
}

func TestWebUIDisabledByDefault(t *testing.T) {
	mux := http.NewServeMux()
	registerWebUI(mux, false)
	for _, path := range []string{"/", "/ui", "/ui/", "/ui/index.html"} {
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))
		if rec.Code != http.StatusNotFound {
			t.Errorf("%s 期望 404，实际 %d", path, rec.Code)
		}
	}
}

func TestWebUIEnabledServesPanel(t *testing.T) {
	mux := http.NewServeMux()
	registerWebUI(mux, true)
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/ui/", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("/ui/ 期望 200，实际 %d", rec.Code)
	}
	if !strings.Contains(rec.Body.String(), "Mugshot UI") {
		t.Errorf("/ui/ 未返回面板内容")
	}
}
