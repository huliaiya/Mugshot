package main

import "testing"

func TestPickServerDeb(t *testing.T) {
	assets := []ghAsset{
		{Name: "Mugshot-1.2.23-release.apk"},
		{Name: "mugshot-server_1.2.23_arm64.deb"},
		{Name: "mugshot-server_1.2.23_amd64.deb"},
		{Name: "mugshot-server_1.2.23_arm64_debian13.deb"},
		{Name: "mugshot-server_1.2.23_amd64_debian13.deb"},
		{Name: "mugshot-server_linux_arm64"},
	}
	cases := []struct {
		arch   string
		deb13  bool
		want   string
		wantOK bool
	}{
		{"arm64", false, "mugshot-server_1.2.23_arm64.deb", true},
		{"amd64", false, "mugshot-server_1.2.23_amd64.deb", true},
		{"arm64", true, "mugshot-server_1.2.23_arm64_debian13.deb", true},
		{"amd64", true, "mugshot-server_1.2.23_amd64_debian13.deb", true},
		{"riscv64", false, "", false},
	}
	for _, c := range cases {
		got, ok := pickServerDeb(assets, c.arch, c.deb13)
		if ok != c.wantOK || got.Name != c.want {
			t.Errorf("pickServerDeb(%s, deb13=%v) = %q,%v; want %q,%v",
				c.arch, c.deb13, got.Name, ok, c.want, c.wantOK)
		}
	}
}

func TestDebArch(t *testing.T) {
	if debArch() != "arm64" && debArch() != "amd64" {
		t.Fatalf("debArch() = %q", debArch())
	}
}

func TestLastLines(t *testing.T) {
	if got := lastLines("a\nb\nc\nd", 2); got != "c\nd" {
		t.Errorf("lastLines = %q", got)
	}
	if got := lastLines("a\nb", 5); got != "a\nb" {
		t.Errorf("lastLines = %q", got)
	}
	if got := lastLines("", 3); got != "" {
		t.Errorf("lastLines = %q", got)
	}
}

func TestLogLooksEmpty(t *testing.T) {
	// 普通用户没 journal 权限时 journalctl 成功退出但内容是 "-- No entries --"
	if !logLooksEmpty("") || !logLooksEmpty("  \n") || !logLooksEmpty("-- No entries --\n") {
		t.Errorf("空日志应判定为没读到内容")
	}
	if logLooksEmpty("12月 09 18:00:00 host mugshot-server[1]: [http] 开始监听 :8080") {
		t.Errorf("有内容时不应判定为空")
	}
}
