package main

// 运行日志缓冲：把 log 输出同时写进内存环形缓冲，供管理端 App 通过
// GET /admin/logs 查看。不依赖 journalctl 权限，Docker / 非 systemd 环境同样可用。

import (
	"bytes"
	"sync"
)

type logRing struct {
	mu    sync.Mutex
	lines []string
	max   int
	// partial 保存尚未遇到换行的半行，避免一次 Write 拆成多段时出现断行。
	partial []byte
}

func newLogRing(max int) *logRing {
	if max <= 0 {
		max = 2000
	}
	return &logRing{max: max}
}

// Write 实现 io.Writer：按行切分后追加，超出上限时丢弃最旧的行。
func (r *logRing) Write(p []byte) (int, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	total := len(p)
	for len(p) > 0 {
		i := bytes.IndexByte(p, '\n')
		if i < 0 {
			r.partial = append(r.partial, p...)
			break
		}
		line := make([]byte, 0, len(r.partial)+i)
		line = append(line, r.partial...)
		line = append(line, p[:i]...)
		r.partial = r.partial[:0]
		r.lines = append(r.lines, string(line))
		if len(r.lines) > r.max {
			r.lines = r.lines[len(r.lines)-r.max:]
		}
		p = p[i+1:]
	}
	return total, nil
}

// Lines 返回最近 n 行（n<=0 或超过已有行数时返回全部）。
func (r *logRing) Lines(n int) []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	if n <= 0 || n > len(r.lines) {
		n = len(r.lines)
	}
	out := make([]string, n)
	copy(out, r.lines[len(r.lines)-n:])
	return out
}

// logBuffer 是全局运行日志缓冲，由 main 在启动时挂到 log 输出上。
var logBuffer = newLogRing(2000)
