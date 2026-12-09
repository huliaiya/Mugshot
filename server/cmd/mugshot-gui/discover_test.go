package main

import "testing"

func TestParseSSListen(t *testing.T) {
	out := `LISTEN 0      4096         0.0.0.0:8080       0.0.0.0:*
LISTEN 0      511             [::]:22            [::]:*
LISTEN 0      4096       127.0.0.1:18099      0.0.0.0:*
`
	got := parseSSListen(out)
	want := []string{"8080", "22", "18099"}
	if len(got) != len(want) {
		t.Fatalf("parseSSListen = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("parseSSListen = %v, want %v", got, want)
		}
	}
}

func TestParseNetstatListen(t *testing.T) {
	out := `Active Internet connections (only servers)
Proto Recv-Q Send-Q Local Address           Foreign Address         State
tcp        0      0 0.0.0.0:8080            0.0.0.0:*               LISTEN
tcp6       0      0 :::22                   :::*                    LISTEN
udp        0      0 0.0.0.0:68              0.0.0.0:*               LISTEN
`
	got := parseNetstatListen(out)
	want := []string{"8080", "22"}
	if len(got) != len(want) {
		t.Fatalf("parseNetstatListen = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("parseNetstatListen = %v, want %v", got, want)
		}
	}
}

func TestAppendPort(t *testing.T) {
	cases := []struct {
		addr string
		want string
	}{
		{"0.0.0.0:8080", "8080"},
		{"[::]:18099", "18099"},
		{"*:9000", "9000"},
		{"127.0.0.1:0", ""},
		{"garbage", ""},
	}
	for _, c := range cases {
		got := appendPort(nil, c.addr)
		if c.want == "" {
			if len(got) != 0 {
				t.Errorf("appendPort(%q) = %v, want empty", c.addr, got)
			}
			continue
		}
		if len(got) != 1 || got[0] != c.want {
			t.Errorf("appendPort(%q) = %v, want [%s]", c.addr, got, c.want)
		}
	}
	// 重复端口只保留一个
	got := appendPort(appendPort(nil, "0.0.0.0:8080"), "[::]:8080")
	if len(got) != 1 {
		t.Errorf("去重失败: %v", got)
	}
}
