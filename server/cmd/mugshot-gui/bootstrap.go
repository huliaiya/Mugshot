package main

// 本机服务端缺失时的兜底安装：很多用户只下载了带 gui 标识的单个文件，
// 它只是管理界面，没有后台服务就会一直 connection refused。
// 这里让 GUI 自己把官方 .deb 下载下来并用 apt 安装，装完 postinst 会建用户、
// 生成配置并启动 systemd 服务，界面随后自动恢复连接。

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"

	"fyne.io/fyne/v2"
)

const defaultGithubRepo = "huliaiya/Mugshot"

// defaultInstallHint 服务端完全没装时的引导文案。
const defaultInstallHint = "检测到本机没有运行中的 mugshot-server：当前只装了管理界面，需要一并安装后台服务。"

// serverInstalled 判断本机是否已经装过服务端（用于区分"没装"与"装了但没运行"）。
func serverInstalled() bool {
	return serverInstallKind() != ""
}

// serverInstallKind 返回本机服务端的安装方式：deb（/usr/bin）、opt（install.sh 装到 /opt/mugshot），
// 都没找到时返回空串。
func serverInstallKind() string {
	if st, err := os.Stat("/usr/bin/mugshot-server"); err == nil && !st.IsDir() {
		return "deb"
	}
	if st, err := os.Stat("/opt/mugshot/mugshot-server"); err == nil && !st.IsDir() {
		return "opt"
	}
	return ""
}

type ghAsset struct {
	Name string `json:"name"`
	URL  string `json:"browser_download_url"`
}

type ghRelease struct {
	Tag    string    `json:"tag_name"`
	Assets []ghAsset `json:"assets"`
}

// distroIsDebian13 判断本机是否为 Debian 13（trixie），决定下载带 debian13 标识的包。
func distroIsDebian13() bool {
	data, err := os.ReadFile("/etc/os-release")
	if err != nil {
		return false
	}
	text := strings.ToLower(string(data))
	if !strings.Contains(text, "id=debian") && !strings.Contains(text, "id=\"debian\"") {
		return false
	}
	return strings.Contains(text, "trixie") || strings.Contains(text, "version_id=\"13\"") ||
		strings.Contains(text, "version_id=13")
}

func debArch() string {
	if runtime.GOARCH == "amd64" {
		return "amd64"
	}
	return "arm64"
}

// pickServerDeb 从 Release 资产里挑出匹配当前架构与系统的服务端 deb。
func pickServerDeb(assets []ghAsset, arch string, wantDebian13 bool) (ghAsset, bool) {
	for _, a := range assets {
		n := a.Name
		if !strings.HasPrefix(n, "mugshot-server_") || !strings.HasSuffix(n, ".deb") {
			continue
		}
		if !strings.Contains(n, "_"+arch+".") && !strings.Contains(n, "_"+arch+"_") {
			continue
		}
		if strings.Contains(n, "debian13") != wantDebian13 {
			continue
		}
		return a, true
	}
	return ghAsset{}, false
}

func latestReleaseAssets(repo string) (*ghRelease, error) {
	if repo == "" {
		repo = defaultGithubRepo
	}
	req, err := http.NewRequest(http.MethodGet, "https://api.github.com/repos/"+repo+"/releases/latest", nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("User-Agent", "mugshot-gui")
	hc := &http.Client{Timeout: 20 * time.Second}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("GitHub API 返回 %s", resp.Status)
	}
	var rel ghRelease
	if err := json.NewDecoder(io.LimitReader(resp.Body, 4<<20)).Decode(&rel); err != nil {
		return nil, err
	}
	return &rel, nil
}

func downloadDeb(url, dest string) error {
	hc := &http.Client{Timeout: 10 * time.Minute}
	resp, err := hc.Get(url)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("下载返回 %s", resp.Status)
	}
	f, err := os.Create(dest)
	if err != nil {
		return err
	}
	defer f.Close()
	if _, err := io.Copy(f, io.LimitReader(resp.Body, 256<<20)); err != nil {
		return err
	}
	// deb 是 ar 归档，校验魔数避免把 404 页面当成安装包
	head := make([]byte, 8)
	if _, err := f.ReadAt(head, 0); err != nil {
		return err
	}
	if string(head) != "!<arch>\n" {
		return errors.New("下载内容不是有效的 .deb 安装包")
	}
	return nil
}

// installDeb 用 apt 安装本地 deb（自动补齐依赖）；非 root 时走 pkexec 提权。
func installDeb(path string) (string, error) {
	args := []string{"apt-get", "install", "-y", path}
	if os.Geteuid() != 0 {
		args = append([]string{"pkexec"}, args...)
	}
	cmd := exec.Command(args[0], args[1:]...)
	cmd.Env = append(os.Environ(), "DEBIAN_FRONTEND=noninteractive")
	out, err := cmd.CombinedOutput()
	text := strings.TrimSpace(string(out))
	if err != nil {
		if text == "" {
			text = err.Error()
		}
		return text, fmt.Errorf("安装失败：%s", lastLines(text, 6))
	}
	return text, nil
}

func lastLines(s string, n int) string {
	lines := strings.Split(strings.TrimSpace(s), "\n")
	if len(lines) > n {
		lines = lines[len(lines)-n:]
	}
	return strings.Join(lines, "\n")
}

// setInstallState 更新"一键安装"区域的提示与按钮可用状态（只能在界面线程调用）。
func (u *ui) setInstallState(hint string, enabled bool) {
	if u.installHint == nil || u.installBtn == nil {
		return
	}
	u.installHint.SetText(hint)
	if enabled {
		u.installBtn.Enable()
	} else {
		u.installBtn.Disable()
	}
}

// installServer 一键安装本机服务端（未安装时）。
func (u *ui) installServer() { u.runDebInstall("安装") }

// upgradeByDeb 用 deb 升级已安装的服务端（自更新不可用时，例如 deb 装法 /usr 只读）。
func (u *ui) upgradeByDeb() { u.runDebInstall("升级") }

// runDebInstall 下载官方 deb 并用 apt 安装/升级，全程写入安装日志。
func (u *ui) runDebInstall(action string) {
	if u.installBusy.Load() {
		return
	}
	u.installBusy.Store(true)
	u.setInstallState("正在查询最新版本……", false)
	u.appendInstallLog("开始" + action + "本机服务端（deb）")
	go func() {
		defer u.installBusy.Store(false)
		report := func(hint string, enabled bool) {
			u.appendInstallLog(hint)
			fyne.Do(func() { u.setInstallState(hint, enabled) })
		}
		rel, err := latestReleaseAssets(defaultGithubRepo)
		if err != nil {
			report("获取版本信息失败："+err.Error()+"。可手动安装：sudo apt install ./mugshot-server_*_"+debArch()+".deb", true)
			return
		}
		u.appendInstallLog("最新发布版本 " + rel.Tag)
		want13 := distroIsDebian13()
		asset, ok := pickServerDeb(rel.Assets, debArch(), want13)
		if !ok {
			report(fmt.Sprintf("发布版 %s 里没有匹配本机（%s）的安装包，请到 GitHub Release 手动下载安装", rel.Tag, debArch()), true)
			return
		}
		dest := filepath.Join(os.TempDir(), "mugshot-server-install.deb")
		report("正在下载 "+asset.Name+"……", false)
		if err := downloadDeb(asset.URL, dest); err != nil {
			report("下载失败："+err.Error(), true)
			return
		}
		defer os.Remove(dest)
		u.appendInstallLog("下载完成，校验通过")
		report("正在"+action+"（可能弹出授权窗口，请确认）……", false)
		out, err := installDeb(dest)
		if err != nil {
			u.appendInstallLog("apt 输出：\n" + lastLines(out, 20))
			report(err.Error(), true)
			return
		}
		if tail := lastLines(out, 8); tail != "" {
			u.appendInstallLog("apt 输出：\n" + tail)
		}
		report("服务端已"+action+"，正在连接……", false)
		u.online.Store(false)
		// 装完服务由 postinst 拉起，轮询会自动恢复；这里再主动试一次加速反馈
		for i := 0; i < 15; i++ {
			time.Sleep(2 * time.Second)
			u.refreshHealth()
			if u.online.Load() {
				report("服务端已就绪", true)
				u.verifyInstalledVersion(asset.Name)
				return
			}
		}
		report("已"+action+"，但服务仍未响应，请点\"启动服务\"或查看运行日志", true)
	}()
}

// verifyInstalledVersion 校验装上的服务端是不是下载的那一版（按 deb 文件名里的构建哈希比对）。
func (u *ui) verifyInstalledVersion(assetName string) {
	parts := strings.Split(assetName, "_")
	if len(parts) < 2 {
		return
	}
	want := parts[1]
	if want == "" {
		return
	}
	data, err := u.client().get("/health", false)
	if err != nil {
		return
	}
	var h healthResp
	if json.Unmarshal(data, &h) != nil || h.Version == "" {
		return
	}
	if !strings.Contains(want, h.Version) {
		u.appendInstallLog("⚠ 装上的服务端版本是 " + h.Version + "，与下载的 " + want + " 不一致")
		return
	}
	u.appendInstallLog("已确认服务端版本 " + h.Version)
}

// showInstallOffer 在本机服务端不可达时给出引导：没装就提供一键安装，
// 已装但没运行就只提示点"启动服务"，服务在跑但端口不通则提供"查找实际端口"。
// 安装进行中不覆盖当前提示，且只在状态变化时才改写文案，避免把失败原因冲掉。
func (u *ui) showInstallOffer(show bool) {
	if u.installBox == nil || u.installBusy.Load() {
		return
	}
	state := ""
	if show {
		switch {
		case !serverInstalled():
			state = "install"
		default:
			// 服务状态读后台缓存：界面线程里执行 systemctl 会卡住整个窗口。
			svc, ok := serviceStateCached()
			if !ok {
				return
			}
			if svc == "active" {
				state = "unreachable"
			} else {
				state = "installed"
			}
		}
	}
	if state == u.installOffer {
		return
	}
	u.installOffer = state
	switch state {
	case "":
		u.installBox.Hide()
	case "unreachable":
		u.installBox.Show()
		u.installHint.SetText("服务正在运行，但当前地址连不上：多半是端口对不上。可点下方按钮自动找出它实际监听的端口。")
		u.installBtn.Hide()
		u.findBtn.Show()
	case "installed":
		u.installBox.Show()
		u.installHint.SetText("本机服务端已安装但未在运行：请点\"启动服务\"；若启动失败，可到\"运行日志\"页查看原因。")
		u.installBtn.Hide()
		u.findBtn.Hide()
	default:
		u.installBox.Show()
		u.installHint.SetText(defaultInstallHint)
		u.installBtn.Show()
		u.findBtn.Hide()
	}
}

// serverURLIsLocal 判断当前配置的服务端地址是否指向本机。
func (u *ui) serverURLIsLocal() bool {
	host := ""
	if pu, err := url.Parse(u.serverURL()); err == nil {
		host = pu.Hostname()
	}
	return isLocalHost(host)
}
