"""插件自更新：检查远端分支、读取提交日志，以及可选的 git 拉取更新。

AstrBot 推荐在 WebUI「插件」页更新插件，所以默认只做检查并给出提示；
只有显式打开 allow_git_update 才会用 git 覆盖本地目录（更新后需重载插件生效）。

注意：CI 每次发布都会把插件目录做成新的孤儿提交 force push 到分支，
所以本地提交哈希与远端不一致并不一定代表功能有变化（云崽版同样如此）。
"""

import asyncio
import os
import time
from datetime import datetime

import aiohttp
from astrbot.api import logger

from .config import config

PLUGIN_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GITHUB_API = "https://api.github.com"
# 直连不可用时依次尝试的镜像前缀
MIRROR_PREFIXES = ("https://ghfast.top/", "https://gh-proxy.com/")
FETCH_TIMEOUT = 10
CACHE_TTL = 300

_cache = None  # {"ts": 秒级时间戳, "data": 检查结果}
_updating = False


def _repo():
    return str(config.get("github_repo") or "huliaiya/Mugshot").strip()


def _branch():
    return str(config.get("update_branch") or "astrbot-plugin").strip()


def _clone_urls():
    """仓库地址候选：用户配置的镜像优先，其次直连，最后内置镜像。"""
    base = f"https://github.com/{_repo()}"
    mirror = str(config.get("github_mirror") or "").strip().rstrip("/")
    if mirror:
        return [mirror if "github.com" in mirror else f"{mirror}/{base}"]
    return [base] + [f"{prefix}{base}" for prefix in MIRROR_PREFIXES]


async def _git(*args, timeout=60):
    """在插件目录执行 git 命令，返回 (退出码, stdout, stderr)。"""
    proc = await asyncio.create_subprocess_exec(
        "git",
        *args,
        cwd=PLUGIN_DIR,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        out, err = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        raise RuntimeError("git 命令超时") from None
    return proc.returncode, out.decode("utf-8", "replace").strip(), err.decode("utf-8", "replace").strip()


def _is_git_repo():
    return os.path.isdir(os.path.join(PLUGIN_DIR, ".git"))


async def _api_json(path, params=None):
    url = f"{GITHUB_API}{path}"
    timeout = aiohttp.ClientTimeout(total=FETCH_TIMEOUT)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.get(url, params=params, headers={"Accept": "application/vnd.github+json"}) as resp:
            if resp.status != 200:
                raise RuntimeError(f"GitHub API HTTP {resp.status}")
            return await resp.json()


async def local_commit():
    """本地插件目录的短提交哈希；非 git 安装返回空串。"""
    if not _is_git_repo():
        return ""
    try:
        code, out, _ = await _git("rev-parse", "--short", "HEAD", timeout=15)
    except Exception as err:
        logger.debug(f"[Mugshot] 读取本地提交失败：{err}")
        return ""
    return out if code == 0 else ""


async def _remote_commit_via_git():
    """GitHub API 不可用时用 git ls-remote 兜底。"""
    for url in _clone_urls():
        try:
            code, out, _ = await _git("ls-remote", url, f"refs/heads/{_branch()}", timeout=30)
        except Exception:
            continue
        if code == 0 and out:
            return out.split()[0][:7]
    return ""


async def check_for_update(force=False):
    """检查远端分支是否有新提交。结果带 5 分钟缓存。"""
    global _cache
    now = time.time()
    if not force and _cache and now - _cache["ts"] < CACHE_TTL:
        return _cache["data"]

    current = await local_commit()
    latest = ""
    error = ""
    try:
        data = await _api_json(f"/repos/{_repo()}/commits/{_branch()}")
        latest = str(data.get("sha") or "")[:7]
    except Exception as err:
        error = str(err)
        latest = await _remote_commit_via_git()
        if not latest:
            logger.warning(f"[Mugshot] 检查插件更新失败：{error}")

    data = {
        "current": current or "未知（非 git 安装）",
        "latest": latest or "未知",
        "updateAvailable": bool(current and latest and current != latest),
        "git": bool(current),
        "error": "" if latest else error,
    }
    _cache = {"ts": now, "data": data}
    return data


async def update_plugin():
    """用 git 把插件目录更新到远端分支最新提交。"""
    global _updating, _cache
    if _updating:
        return {"ok": False, "message": "正在更新中，请稍候再试"}
    if not config.get("allow_git_update"):
        return {
            "ok": False,
            "message": "自动更新已关闭（allow_git_update=false），请在 AstrBot WebUI「插件」页更新本插件",
        }
    if not _is_git_repo():
        return {"ok": False, "message": "插件目录不是 git 仓库，无法自动更新，请在 WebUI 更新"}

    _updating = True
    try:
        last_err = ""
        for url in _clone_urls():
            try:
                code, _, err = await _git("fetch", "--depth", "1", url, _branch(), timeout=120)
                if code != 0:
                    last_err = err or f"git fetch 失败（退出码 {code}）"
                    continue
                code, _, err = await _git("reset", "--hard", "FETCH_HEAD", timeout=60)
                if code != 0:
                    last_err = err or f"git reset 失败（退出码 {code}）"
                    continue
            except Exception as err:
                last_err = str(err)
                continue
            _cache = None
            current = await local_commit()
            logger.info(f"[Mugshot] 插件已更新到 {current}（{url}）")
            return {"ok": True, "message": f"插件已更新到 {current or '最新提交'}，请在 WebUI 重载插件后生效"}
        return {"ok": False, "message": f"更新失败：{last_err or '所有地址都不可用'}"}
    finally:
        _updating = False


def _format_commit_time(value):
    """GitHub API 的 ISO 时间 -> 本地时区的 MM-DD HH:mm。"""
    if not value:
        return "-"
    try:
        return datetime.fromisoformat(str(value).replace("Z", "+00:00")).astimezone().strftime("%m-%d %H:%M")
    except ValueError:
        return str(value)


async def update_log(limit=10):
    """读取远端分支最近若干条提交：[{sha, time, message}]，失败时回退本地 git log。"""
    try:
        data = await _api_json(f"/repos/{_repo()}/commits", {"sha": _branch(), "per_page": limit})
        items = []
        for c in data:
            commit = c.get("commit") or {}
            message = str(commit.get("message") or "").splitlines()
            items.append({
                "sha": str(c.get("sha") or "")[:7],
                "time": _format_commit_time((commit.get("committer") or {}).get("date")),
                "message": message[0] if message else "(无提交说明)",
            })
        return items
    except Exception as err:
        logger.warning(f"[Mugshot] 读取远端更新日志失败：{err}")

    if not _is_git_repo():
        return []
    try:
        code, out, _ = await _git("log", f"-{limit}", "--pretty=format:%h %ad %s", "--date=format:%m-%d %H:%M", timeout=30)
    except Exception:
        return []
    if code != 0 or not out:
        return []
    items = []
    for line in out.splitlines():
        parts = line.split(" ", 2)
        if len(parts) == 3:
            items.append({"sha": parts[0], "time": parts[1], "message": parts[2]})
    return items


def plugin_version():
    """从 metadata.yaml 读取插件版本号（读不到返回空串）。"""
    path = os.path.join(PLUGIN_DIR, "metadata.yaml")
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                if line.startswith("version:"):
                    return line.split(":", 1)[1].strip().strip("\"'")
    except OSError:
        pass
    return ""
