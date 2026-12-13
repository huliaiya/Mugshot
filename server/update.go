package main

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Release describes a GitHub release relevant to self-update.
type Release struct {
	Tag         string   `json:"tag_name"`
	Notes       string   `json:"body"`
	PublishedAt string   `json:"published_at"`
	Assets      []Asset  `json:"assets"`
	downloadURL string   // fallback asset URL when the API is unavailable
	assetNames  []string // fallback asset names
}

type Asset struct {
	Name               string `json:"name"`
	Size               int64  `json:"size"`
	BrowserDownloadURL string `json:"browser_download_url"`
	// GitHub 新版 API 提供 digest（"sha256:<hex>"），用于下载后完整性校验
	Digest string `json:"digest"`
}

var httpClient = &http.Client{Timeout: 20 * time.Second}

// 更新检查缓存：/version、/admin/*、GUI、插件请求可能频繁触发，
// 统一走 10 分钟 TTL 缓存；显式刷新（CLI --check-update）强制绕过。
var (
	relCacheMu     sync.Mutex
	relCache       *Release
	relCacheErr    error
	relCacheAt     time.Time
	relCacheOK     bool
	relCacheTTL    = 10 * time.Minute
	relCacheErrTTL = 60 * time.Second
)

// CheckLatestRelease queries GitHub Releases with failover: primary source is
// the REST API; when it fails (rate limit / network), a redirect scrape of
// /releases/latest is used so update checks keep working.
// 结果带 TTL 缓存，成功 10 分钟、失败 60 秒。
func CheckLatestRelease(cfg *Config) (*Release, error) {
	return checkLatestRelease(cfg, false)
}

// CheckLatestReleaseForce 强制刷新（绕过缓存）。
func CheckLatestReleaseForce(cfg *Config) (*Release, error) {
	return checkLatestRelease(cfg, true)
}

func checkLatestRelease(cfg *Config, force bool) (*Release, error) {
	repo := cfg.GetGithubRepo()
	if repo == "" {
		return nil, errors.New("未配置 github_repo，无法检查更新（可在 config.json 设置 github_repo 或环境变量 MUGSHOT_GITHUB_REPO）")
	}

	relCacheMu.Lock()
	defer relCacheMu.Unlock()
	if !force {
		ttl := relCacheErrTTL
		if relCacheOK {
			ttl = relCacheTTL
		}
		if relCache != nil && time.Since(relCacheAt) < ttl {
			return relCache, relCacheErr
		}
	}

	rel, apiErr := fetchViaAPI(repo)
	if apiErr == nil {
		relCache, relCacheErr, relCacheAt, relCacheOK = rel, nil, time.Now(), true
		return rel, nil
	}
	log.Printf("[update] GitHub API 检查失败（%v），尝试备用源", apiErr)

	rel, err := fetchViaRedirect(repo)
	if err != nil {
		relCache, relCacheErr, relCacheAt, relCacheOK = nil, fmt.Errorf("主源与备用源均失败: api=%v fallback=%v", apiErr, err), time.Now(), false
		return nil, relCacheErr
	}
	relCache, relCacheErr, relCacheAt, relCacheOK = rel, nil, time.Now(), true
	return rel, nil
}

func fetchViaAPI(repo string) (*Release, error) {
	req, err := http.NewRequest(http.MethodGet, "https://api.github.com/repos/"+repo+"/releases/latest", nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("User-Agent", "mugshot-server/"+version)
	resp, err := httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("GitHub API 返回 %s", resp.Status)
	}
	var rel Release
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&rel); err != nil {
		return nil, err
	}
	if rel.Tag == "" {
		return nil, errors.New("响应中缺少 tag_name")
	}
	return &rel, nil
}

func fetchViaRedirect(repo string) (*Release, error) {
	url := "https://github.com/" + repo + "/releases/latest"
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "mugshot-server/"+version)
	resp, err := httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	finalURL := resp.Request.URL.String()
	idx := strings.LastIndex(finalURL, "/tag/")
	if idx < 0 {
		return nil, fmt.Errorf("无法从 %s 解析版本号", finalURL)
	}
	tag := finalURL[idx+len("/tag/"):]
	if tag == "" {
		return nil, errors.New("备用源未返回版本号")
	}
	arch := "arm64"
	if runtime.GOARCH == "amd64" {
		arch = "amd64"
	}
	binName := "mugshot-server_linux_" + arch
	dl := "https://github.com/" + repo + "/releases/download/" + tag + "/" + binName
	return &Release{
		Tag:         tag,
		Notes:       "",
		downloadURL: dl,
		assetNames:  []string{binName},
	}, nil
}

// NewerThan compares version tags like v1.2.3 / 1.2.3 numerically.
func NewerThan(tag, current string) bool {
	a, aok := parseVersion(tag)
	b, bok := parseVersion(current)
	if !aok || !bok {
		return false
	}
	for i := 0; i < 3; i++ {
		if a[i] != b[i] {
			return a[i] > b[i]
		}
	}
	return false
}

func parseVersion(v string) ([3]int, bool) {
	var out [3]int
	v = strings.TrimSpace(v)
	v = strings.TrimPrefix(v, "v")
	v = strings.TrimPrefix(v, "V")
	if i := strings.IndexAny(v, "-+"); i >= 0 {
		v = v[:i]
	}
	parts := strings.Split(v, ".")
	if len(parts) == 0 || parts[0] == "" {
		return out, false
	}
	for i := 0; i < 3 && i < len(parts); i++ {
		n, err := strconv.Atoi(strings.TrimSpace(parts[i]))
		if err != nil {
			return out, false
		}
		out[i] = n
	}
	return out, true
}

// pickAsset selects the release asset matching the current platform.
func pickAsset(rel *Release) (name, url string, size int64, digest string) {
	arch := "arm64"
	if runtime.GOARCH == "amd64" {
		arch = "amd64"
	}
	// 优先带版本号的 tar.gz：裸二进制文件名固定（mugshot-server_linux_arm64），
	// 走镜像站时很容易命中旧缓存，装上旧版本还以为更新成功
	for _, a := range rel.Assets {
		if strings.HasPrefix(a.Name, "mugshot-server") && strings.Contains(a.Name, "linux_"+arch) &&
			strings.HasSuffix(a.Name, ".tar.gz") {
			return a.Name, a.BrowserDownloadURL, a.Size, a.Digest
		}
	}
	// 其次是固定文件名的裸二进制
	for _, a := range rel.Assets {
		if strings.Contains(a.Name, "linux_"+arch) && !strings.HasSuffix(a.Name, ".tar.gz") &&
			!strings.HasSuffix(a.Name, ".zip") && strings.HasPrefix(a.Name, "mugshot-server") {
			return a.Name, a.BrowserDownloadURL, a.Size, a.Digest
		}
	}
	// 最后是任意 tar.gz 包
	for _, a := range rel.Assets {
		if strings.Contains(a.Name, "linux_"+arch) && strings.HasSuffix(a.Name, ".tar.gz") {
			return a.Name, a.BrowserDownloadURL, a.Size, a.Digest
		}
	}
	// fallback: URL constructed without asset list (redirect source)
	if rel.downloadURL != "" {
		return rel.assetNames[0], rel.downloadURL, 0, ""
	}
	return "", "", 0, ""
}

// verifyBinaryRelease 执行下载到的二进制 --version，确认它的发布版本就是期望的那一版。
// 镜像站缓存旧文件、下载被截断或投毒时，这里会拦下来而不是把旧版换上去。
func verifyBinaryRelease(path, wantTag string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, path, "--version").CombinedOutput()
	if err != nil {
		return fmt.Errorf("无法校验下载的二进制（%v）", err)
	}
	// 输出形如：[mugshot-server] version=dbff9cfc release=1.2.30 commit=dbff9cfc go=1.24
	got := ""
	for _, f := range strings.Fields(string(out)) {
		if strings.HasPrefix(f, "release=") {
			got = strings.TrimPrefix(f, "release=")
		}
	}
	want := strings.TrimPrefix(strings.TrimSpace(wantTag), "v")
	if got == "" || got != want {
		return fmt.Errorf("下载到的版本是 %q，期望 %q（镜像站可能缓存了旧文件），请清空 github_mirror 后重试", got, want)
	}
	return nil
}

func applyMirror(cfg *Config, url string) string {
	mirror := strings.TrimRight(cfg.GetGithubMirror(), "/")
	if mirror == "" {
		return url
	}
	return mirror + "/" + url
}

// SelfUpdate downloads the newest release, validates it and atomically
// replaces the running binary. The caller is expected to exit afterwards and
// let systemd Restart=always bring the new version up.
func SelfUpdate(cfg *Config, rel *Release) error {
	name, url, size, digest := pickAsset(rel)
	if url == "" {
		return errors.New("该 Release 没有匹配当前平台的资产（需要 linux_arm64/linux_amd64）")
	}
	url = applyMirror(cfg, url)
	log.Printf("[update] 开始下载 %s (%s)", name, url)

	exePath, err := os.Executable()
	if err != nil {
		return err
	}
	exePath, err = filepath.Abs(exePath)
	if err != nil {
		return err
	}
	tmp := exePath + ".update.tmp"

	if strings.HasSuffix(name, ".tar.gz") {
		err = downloadTarGzBinary(url, tmp)
	} else {
		err = downloadFile(url, tmp)
	}
	if err != nil {
		return fmt.Errorf("下载失败: %w", err)
	}
	st, err := os.Stat(tmp)
	if err != nil || st.Size() < 1024 {
		osRemove(tmp)
		return fmt.Errorf("下载内容异常（size=%d）", fileSizeOrZero(tmp))
	}
	// 只有单文件资产才能按声明大小校验；tar.gz 解包后大小本来就不一样
	if !strings.HasSuffix(name, ".tar.gz") && size > 0 && st.Size() != size {
		osRemove(tmp)
		return fmt.Errorf("下载大小 %d 与 Release 声明的 %d 不一致（镜像站可能返回了旧文件），已放弃更新", st.Size(), size)
	}
	// 完整性与来源校验：GitHub 给出 sha256 时先比对，镜像站缓存旧包/被投毒会在这里拦下。
	// tar.gz 下载时不落原始压缩包（边下边解），无法按 digest 校验，由下面的
	// --version 实测兜底。
	if digest != "" && !strings.HasSuffix(name, ".tar.gz") {
		want := strings.TrimPrefix(digest, "sha256:")
		got, hashErr := sha256File(tmp)
		if hashErr != nil || !strings.EqualFold(got, want) {
			osRemove(tmp)
			return fmt.Errorf("下载文件 SHA-256 校验不通过（期望 %s…，实际 %s…）", want[:min(12, len(want))], got)
		}
	}
	if err := os.Chmod(tmp, 0755); err != nil {
		osRemove(tmp)
		return err
	}
	// 替换前实测二进制版本：装错版本比不更新更糟
	if err := verifyBinaryRelease(tmp, rel.Tag); err != nil {
		osRemove(tmp)
		return err
	}
	if err := os.Rename(tmp, exePath); err != nil {
		osRemove(tmp)
		return err
	}
	log.Printf("[update] 已替换二进制 %s → 版本 %s", exePath, rel.Tag)
	return nil
}

// ErrInstallDirNotWritable 表示安装目录不可写（通常是 root 安装、服务以普通用户运行）。
var ErrInstallDirNotWritable = errors.New("安装目录不可写")

// downloadVerified 把最新 Release 的可执行文件下载到 dir 并完成全部校验：
// 大小 / SHA-256 / chmod / 实测 --version。返回落盘路径。
// 任何一步不通过都会删掉临时文件并报错，调用方可以放心地把它当作“已验证的新二进制”。
func downloadVerified(cfg *Config, rel *Release, dir string) (string, error) {
	name, url, size, digest := pickAsset(rel)
	if url == "" {
		return "", errors.New("该 Release 没有匹配当前平台的资产（需要 linux_arm64/linux_amd64）")
	}
	url = applyMirror(cfg, url)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return "", err
	}
	tmp := filepath.Join(dir, "mugshot-server.new")
	log.Printf("[update] 下载 %s (%s)", name, url)
	var err error
	if strings.HasSuffix(name, ".tar.gz") {
		err = downloadTarGzBinary(url, tmp)
	} else {
		err = downloadFile(url, tmp)
	}
	if err != nil {
		osRemove(tmp)
		return "", fmt.Errorf("下载失败: %w", err)
	}
	st, statErr := os.Stat(tmp)
	if statErr != nil || st.Size() < 1024 {
		osRemove(tmp)
		return "", fmt.Errorf("下载内容异常（size=%d）", fileSizeOrZero(tmp))
	}
	if !strings.HasSuffix(name, ".tar.gz") && size > 0 && st.Size() != size {
		osRemove(tmp)
		return "", fmt.Errorf("下载大小 %d 与 Release 声明的 %d 不一致（镜像站可能返回了旧文件），已放弃更新", st.Size(), size)
	}
	if digest != "" && !strings.HasSuffix(name, ".tar.gz") {
		want := strings.TrimPrefix(digest, "sha256:")
		got, hashErr := sha256File(tmp)
		if hashErr != nil || !strings.EqualFold(got, want) {
			osRemove(tmp)
			return "", fmt.Errorf("下载文件 SHA-256 校验不通过（期望 %s…，实际 %s…）", want[:min(12, len(want))], got)
		}
	}
	if err := os.Chmod(tmp, 0755); err != nil {
		osRemove(tmp)
		return "", err
	}
	if err := verifyBinaryRelease(tmp, rel.Tag); err != nil {
		osRemove(tmp)
		return "", err
	}
	return tmp, nil
}

// SelfUpdateWithSudo 在安装目录不可写时用 sudo 提权（同目录 .new + mv 原子替换）替换二进制。
// 密码通过 stdin 交给 `sudo -S`，不出现在命令行（ps 看不到），也不写日志。
// 下载、校验、--version 实测都在本地临时目录完成，未通过校验绝不动线上文件。
func SelfUpdateWithSudo(cfg *Config, rel *Release, password string) error {
	password = strings.TrimSpace(password)
	if password == "" {
		return errors.New("未提供 sudo 密码")
	}
	if strings.ContainsAny(password, "\n\r\x00") {
		return errors.New("sudo 密码包含非法字符")
	}

	exePath, err := os.Executable()
	if err != nil {
		return err
	}
	if exePath, err = filepath.Abs(exePath); err != nil {
		return err
	}
	// 先解引用，避免穿过软链接替换到别处
	if resolved, err := filepath.EvalSymlinks(exePath); err == nil {
		exePath = resolved
	}

	// 目标目录不可写，临时文件只能落在系统临时目录（/tmp 通常可写）
	staging, err := os.MkdirTemp("", "mugshot-update-")
	if err != nil {
		return fmt.Errorf("无法创建临时目录: %w", err)
	}
	defer os.RemoveAll(staging)
	tmp, err := downloadVerified(cfg, rel, staging)
	if err != nil {
		return err
	}

	// 先备份旧二进制：替换成功但这个版本跑不起来时，用户还有回滚的凭据
	if err := sudoRun(password, "cp", "-f", exePath, filepath.Join(staging, "mugshot-server.old")); err != nil {
		log.Printf("[update] 备份旧二进制失败（继续尝试替换）: %v", err)
	}
	// 同目录写入 .new 再 mv 覆盖：mv 落在同一文件系统是原子 rename，
	// 不会出现"旧文件已被截断、新文件还没写完"的中间态。
	newPath := exePath + ".new"
	cleanup := func() {
		_ = sudoRun(password, "rm", "-f", newPath)
	}
	if err := sudoRun(password, "cp", "-f", tmp, newPath); err != nil {
		cleanup()
		return fmt.Errorf("提权写入新二进制失败: %w", err)
	}
	if err := sudoRun(password, "chmod", "0755", newPath); err != nil {
		cleanup()
		return fmt.Errorf("提权设置权限失败: %w", err)
	}
	if err := sudoRun(password, "mv", "-f", newPath, exePath); err != nil {
		cleanup()
		return fmt.Errorf("提权替换失败: %w", err)
	}
	log.Printf("[update] 已提权替换二进制 %s → 版本 %s", exePath, rel.Tag)
	return nil
}

// sudoRun 以 sudo 身份执行命令，密码经 stdin 传入。
// 返回的错误信息直接给到调用方展示，因此显式剔除密码以免回显到界面或日志。
func sudoRun(password string, args ...string) error {
	cmd := exec.Command("sudo", append([]string{"-S", "-p", "", "-k"}, args...)...)
	cmd.Stdin = strings.NewReader(password + "\n")
	out, err := cmd.CombinedOutput()
	text := strings.TrimSpace(string(out))
	if password != "" {
		text = strings.ReplaceAll(text, password, "***")
	}
	if err != nil {
		if text == "" {
			text = err.Error()
		}
		if strings.Contains(strings.ToLower(text), "not in the sudoers") ||
			strings.Contains(text, "不在 sudoers") {
			return fmt.Errorf("%s（该用户没有 sudo 权限）", text)
		}
		// 只读文件系统：deb 安装的 ProtectSystem=strict 沙箱里 sudo 也写不进去
		if strings.Contains(text, "Read-only file system") ||
			strings.Contains(text, "只读文件系统") {
			return fmt.Errorf("%s（/usr 被 systemd 保护为只读，请改用 deb 升级或在管理端设置里把安装方式改为 /opt/mugshot）", text)
		}
		return errors.New(text)
	}
	return nil
}

func downloadFile(url, dest string) error {
	resp, err := httpClient.Get(url)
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
	_, err = io.Copy(f, io.LimitReader(resp.Body, 512<<20))
	return err
}

// downloadTarGzBinary extracts the first executable-looking entry (the
// mugshot-server binary) from a tar.gz into dest.
func downloadTarGzBinary(url, dest string) error {
	resp, err := httpClient.Get(url)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("下载返回 %s", resp.Status)
	}
	gz, err := gzip.NewReader(io.LimitReader(resp.Body, 512<<20))
	if err != nil {
		return err
	}
	defer gz.Close()
	tr := tar.NewReader(gz)
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			return errors.New("压缩包中没有找到 mugshot-server 二进制")
		}
		if err != nil {
			return err
		}
		// 只取压缩包内的服务器二进制本体：用 base 名判断，兼容 mugshot-server、
		// mugshot-server_linux_arm64 等打包命名，同时避免把子目录里的同名文件写出去
		base := filepath.Base(hdr.Name)
		if (hdr.Typeflag == tar.TypeReg || hdr.Typeflag == tar.TypeRegA) &&
			strings.HasPrefix(base, "mugshot-server") && !strings.HasSuffix(base, ".tar.gz") {
			f, err := os.Create(dest)
			if err != nil {
				return err
			}
			if _, err := io.Copy(f, io.LimitReader(tr, 512<<20)); err != nil {
				f.Close()
				return err
			}
			return f.Close()
		}
	}
}

func sha256File(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func osRemove(path string) { _ = os.Remove(path) }

func fileSizeOrZero(path string) int64 {
	st, err := os.Stat(path)
	if err != nil {
		return 0
	}
	return st.Size()
}

// UpdateCheckLoop checks for updates at startup and once per day; it only
// logs unless update_auto_apply is explicitly enabled in the config.
// 开关（update_auto_check）每轮都会重新读取，设置页改完立即生效，无需重启。
func UpdateCheckLoop(cfg *Config) {
	time.Sleep(15 * time.Second)
	var lastCheck time.Time
	check := func() {
		if !cfg.GetUpdateAutoCheck() {
			return
		}
		lastCheck = time.Now()
		rel, err := CheckLatestRelease(cfg)
		if err != nil {
			log.Printf("[update] 定期检查更新失败: %v", err)
			return
		}
		if !NewerThan(rel.Tag, releaseTag) {
			log.Printf("[update] 定期检查：当前发布版本 %s 已是最新", releaseTag)
			return
		}
		log.Printf("[update] 发现新版本 %s（当前 %s），可执行 `mugshot-server --update` 或发送 #群主更新", rel.Tag, version)
		if cfg.GetUpdateAutoApply() {
			if err := SelfUpdate(cfg, rel); err == nil {
				log.Printf("[update] update_auto_apply 已启用，即将重启到 %s", rel.Tag)
				time.Sleep(2 * time.Second)
				osExit(0)
			} else {
				log.Printf("[update] 自动更新失败，保持当前版本 %s：%v", releaseTag, err)
			}
		}
	}
	check()
	// 每小时醒来一次：开关打开后最多一小时生效，关闭后立即停止检查。
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for range t.C {
		if lastCheck.IsZero() || time.Since(lastCheck) >= 24*time.Hour {
			check()
		}
	}
}

// ---- 由 root 侧的 mugshot-update.path/.service 消费的更新请求 ----
//
// 标准 systemd 安装带 NoNewPrivileges=true + ProtectSystem=strict：
// 服务进程既不能用 sudo 提权，沙箱内也写不进 /usr 或 /opt（只读）。
// 因此把“已验证的新二进制”放在可写的数据目录，落一个请求文件，
// 由独立的 root 单元来替换并重启服务；管理端不需要提供 sudo 密码。

// UpdateRequest 是落盘的更新请求，由 --apply-update 读取。
type UpdateRequest struct {
	Staged      string `json:"staged"`       // 已验证的新二进制绝对路径
	Target      string `json:"target"`       // 要被替换的线上二进制
	Tag         string `json:"tag"`          // 期望的发布版本（再次实测校验）
	RestartUnit string `json:"restart_unit"` // 替换成功后重启的 systemd 单元
	Asset       string `json:"asset"`        // Release 里的资产名（root 侧据此去 GitHub 复核 digest）
	Digest      string `json:"digest"`       // 资产的 sha256:<hex>
	CreatedAt   int64  `json:"created_at"`
}

// UpdateRequestPath 返回数据目录下的请求文件路径（该目录对服务用户可写）。
func UpdateRequestPath(cfg *Config) string {
	return filepath.Join(cfg.GetDataDir(), "update.request")
}

// StageUpdate 把最新版本下载校验到数据目录，返回落盘路径。
func StageUpdate(cfg *Config, rel *Release) (string, error) {
	return downloadVerified(cfg, rel, filepath.Join(cfg.GetDataDir(), "update"))
}

// WriteUpdateRequest 原子写出更新请求，交给 root 助手执行。
func WriteUpdateRequest(cfg *Config, staged string, rel *Release) (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	if exe, err = filepath.Abs(exe); err != nil {
		return "", err
	}
	if resolved, err := filepath.EvalSymlinks(exe); err == nil {
		exe = resolved
	}
	if abs, err := filepath.Abs(staged); err == nil {
		staged = abs
	}
	asset, _, _, digest := pickAsset(rel)
	if digest == "" || strings.HasSuffix(asset, ".tar.gz") {
		// 没有 GitHub 侧 digest 就无法让 root 助手独立复核，走不了这条通道
		return "", ErrNoAssetDigest
	}
	req := UpdateRequest{
		Staged:      staged,
		Target:      exe,
		Tag:         rel.Tag,
		Asset:       asset,
		Digest:      digest,
		RestartUnit: "mugshot-server",
		CreatedAt:   nowMs(),
	}
	path := UpdateRequestPath(cfg)
	data, err := json.MarshalIndent(req, "", " ")
	if err != nil {
		return "", err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0644); err != nil {
		return "", err
	}
	if err := os.Rename(tmp, path); err != nil {
		osRemove(tmp)
		return "", err
	}
	return path, nil
}

// UpdateHelperInstalled 判断 root 侧的更新助手单元是否已经安装。
func UpdateHelperInstalled() bool {
	for _, p := range []string{
		"/etc/systemd/system/mugshot-update.path",
		"/usr/lib/systemd/system/mugshot-update.path",
		"/lib/systemd/system/mugshot-update.path",
	} {
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return true
		}
	}
	return false
}

var ErrNoAssetDigest = errors.New("Release 资产缺少 GitHub digest，无法以 root 安全更新")

// fetchReleaseByTag 取指定 tag 的 Release（不带缓存，root 助手专用）。
func fetchReleaseByTag(repo, tag string) (*Release, error) {
	req, err := http.NewRequest(http.MethodGet, "https://api.github.com/repos/"+repo+"/releases/tags/"+tag, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("User-Agent", "mugshot-server/"+version)
	resp, err := httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("GitHub API 返回 %s", resp.Status)
	}
	var rel Release
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&rel); err != nil {
		return nil, err
	}
	return &rel, nil
}

// verifyAgainstGitHub 用 GitHub 上的资产 digest 复核待替换文件。
// 请求文件位于服务用户可写目录，只靠 --version 自证可以被伪造，
// 因此以 GitHub（root 助手自己拉取）作为信任锚。
func verifyAgainstGitHub(repo string, req *UpdateRequest) error {
	rel, err := fetchReleaseByTag(repo, req.Tag)
	if err != nil {
		return fmt.Errorf("拉取 Release 信息失败: %w", err)
	}
	var asset *Asset
	for i := range rel.Assets {
		if rel.Assets[i].Name == req.Asset {
			asset = &rel.Assets[i]
			break
		}
	}
	if asset == nil {
		return fmt.Errorf("Release %s 中找不到资产 %s", req.Tag, req.Asset)
	}
	if asset.Digest == "" {
		return ErrNoAssetDigest
	}
	if !strings.EqualFold(strings.TrimPrefix(asset.Digest, "sha256:"), strings.TrimPrefix(req.Digest, "sha256:")) {
		return errors.New("请求里的 digest 与 GitHub 公布的不一致")
	}
	got, err := sha256File(req.Staged)
	if err != nil {
		return err
	}
	want := strings.TrimPrefix(asset.Digest, "sha256:")
	if !strings.EqualFold(got, want) {
		return fmt.Errorf("待替换文件 SHA-256 与 GitHub 公布的不一致（期望 %s…，实际 %s…）", want[:min(12, len(want))], got)
	}
	if asset.Size > 0 {
		if st, err := os.Stat(req.Staged); err != nil || st.Size() != asset.Size {
			return errors.New("待替换文件大小与 GitHub 公布的不一致")
		}
	}
	return nil
}

// ApplyUpdateRequest 由 --apply-update 以 root 身份执行：替换二进制并重启服务。
// repo 非空时先做 GitHub digest 复核（推荐，单元文件里固定仓库）。
func ApplyUpdateRequest(reqPath, repo string) error {
	data, err := os.ReadFile(reqPath)
	if err != nil {
		return fmt.Errorf("读取更新请求失败: %w", err)
	}
	var req UpdateRequest
	if err := json.Unmarshal(data, &req); err != nil {
		return fmt.Errorf("解析更新请求失败: %w", err)
	}
	if req.Staged == "" || req.Target == "" || req.Tag == "" {
		return errors.New("更新请求缺少 staged/target/tag")
	}
	if !filepath.IsAbs(req.Staged) || !filepath.IsAbs(req.Target) {
		return errors.New("更新请求里的路径必须是绝对路径")
	}
	// 第一道：GitHub 公布的 digest（root 侧自己拉取，请求文件伪造不了）
	if repo != "" {
		if err := verifyAgainstGitHub(repo, &req); err != nil {
			return err
		}
	} else {
		log.Printf("[update] 未指定 --apply-update-repo，跳过 GitHub digest 复核（仅靠 --version 自证）")
	}
	// 第二道：实测版本号必须等于期望 tag
	if err := verifyBinaryRelease(req.Staged, req.Tag); err != nil {
		return err
	}
	if err := os.Chmod(req.Staged, 0755); err != nil {
		return err
	}

	// 备份旧二进制到数据目录，便于回滚
	backup := filepath.Join(filepath.Dir(req.Staged), "mugshot-server.old")
	if err := copyFile(req.Target, backup); err != nil {
		log.Printf("[update] 备份旧二进制失败（继续）: %v", err)
	}

	// 同目录 .new + rename：跨文件系统时先完整拷贝，再原子替换
	newPath := req.Target + ".new"
	if err := copyFile(req.Staged, newPath); err != nil {
		osRemove(newPath)
		return fmt.Errorf("写入新二进制失败: %w", err)
	}
	if err := os.Chmod(newPath, 0755); err != nil {
		osRemove(newPath)
		return err
	}
	if err := os.Rename(newPath, req.Target); err != nil {
		osRemove(newPath)
		return fmt.Errorf("替换二进制失败: %w", err)
	}
	log.Printf("[update] root 助手已替换 %s → 版本 %s", req.Target, req.Tag)

	// 请求文件用完即删，避免 path 单元反复触发
	osRemove(reqPath)

	unit := req.RestartUnit
	if unit == "" {
		unit = "mugshot-server"
	}
	if out, err := exec.Command("systemctl", "restart", unit).CombinedOutput(); err != nil {
		log.Printf("[update] 重启 %s 失败: %v（%s）", unit, err, strings.TrimSpace(string(out)))
		return fmt.Errorf("已替换二进制，但重启 %s 失败: %v", unit, err)
	}
	log.Printf("[update] 已重启 %s，新版本 %s 生效", unit, req.Tag)
	return nil
}

func copyFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0755)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}
