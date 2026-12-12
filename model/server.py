"""插件与 mugshot-server 的通信层（aiohttp 实现）。

- HTTP 查询（/health /devices /status /local/config），使用插件 token 鉴权
- WebSocket 订阅（/ws/plugin），接收设备上线/上报广播，断线指数退避重连
- Token 自愈：服务端轮换 Token 后旧值立即失效，这里在收到 401 时
  从本机服务端免授权接口读取新 Token 并重试一次

与云崽版 model/server.js 行为对齐，差异只在实现方式（Node fetch/ws -> aiohttp）。
"""

import asyncio
import json
import re
import socket
import time
from urllib.parse import quote, urlencode, urlparse

import aiohttp
from astrbot.api import logger

from .config import config

DEVICE_EVENTS = {"hello", "device_update", "device_online", "device_offline", "device_removed"}

# WebSocket 握手超时：服务端不可达时部分网络会长时间停在 connecting，
# 没有超时就会一直显示「连接中」且不再重试。
CONNECT_TIMEOUT = 15
# 广播缓存最长信任时长：WS 看似在线但实际已半开时，超过这个时间就回退 HTTP 拉一次
CACHE_MAX_AGE_MS = 10 * 60 * 1000

# 局域网地址段：本机/内网服务绝大多数是明文 HTTP，公网域名默认 HTTPS
PRIVATE_HOST_RE = r"^(10\.|127\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|169\.254\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.)"


def _local_ips():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None):
            ips.add(info[4][0])
    except Exception:
        pass
    return ips


def is_local_host(host):
    """判断地址是否指向本机：回环地址、localhost 或本机网卡的 IP。

    只有指向本机时才允许走免授权的 Token 同步，避免误读另一台机器的服务端。
    """
    h = str(host or "").strip().lower().strip("[]")
    if not h or h in ("localhost", "::1"):
        return True
    if h.startswith("127."):
        return True
    return h in _local_ips()


def local_base_candidates(base):
    """返回读取本机 Token 的候选地址：用户填的地址本身，以及把主机名换成 127.0.0.1 的同端口地址。

    服务端只允许回环来源读取 Token，同机但填了局域网 IP 时走 127.0.0.1 才能读到。
    """
    trimmed = str(base or "").rstrip("/")
    out = [trimmed] if trimmed else []
    try:
        u = urlparse(trimmed)
    except Exception:
        return out
    if not u.hostname:
        return out
    port = u.port or ("443" if u.scheme == "https" else "80")
    loop = f"{u.scheme}://127.0.0.1:{port}"
    if loop not in out:
        out.append(loop)
    return out


def is_local_like_host(host):
    """判断主机名是否属于本机/内网：这类地址按 http 处理更符合实际部署。"""
    h = str(host or "").strip().lower()
    if not h:
        return False
    return h == "localhost" or h == "::1" or h.endswith(".local") or bool(re.match(PRIVATE_HOST_RE, h))


def normalize_scheme(base):
    """保证 base 地址带 http(s):// scheme。

    用户常填 `192.168.1.10:8080`、`mugshot.example.com` 这种无 scheme 的地址，
    直接拼给 aiohttp 会因不合法而连不上。缺省规则：localhost/内网 IP 用 http，
    公网域名用 https；已带 scheme 的输入原样保留。
    """
    trimmed = str(base or "").strip().rstrip("/")
    if not trimmed:
        return ""
    if trimmed.lower().startswith(("http://", "https://", "ws://", "wss://")):
        return trimmed
    host_part = trimmed.split("://")[-1].split("/")[0].split("?")[0].split("#")[0]
    host_only = host_part.rsplit("@", 1)[-1]
    if host_only.startswith("["):
        host_only = host_only[1:].split("]", 1)[0]
    else:
        host_only = host_only.rsplit(":", 1)[0] if host_only.count(":") == 1 else host_only
    scheme = "http" if is_local_like_host(host_only) else "https"
    return f"{scheme}://{trimmed}"


def to_ws_url(base):
    """把 base 地址派生成 ws(s):// URL：https->wss、http->ws，已是 ws(s) 的保持。"""
    normalized = normalize_scheme(base)
    if normalized.startswith("wss://") or normalized.startswith("ws://"):
        return normalized
    if normalized.startswith("https://"):
        return "wss://" + normalized[len("https://"):]
    if normalized.startswith("http://"):
        return "ws://" + normalized[len("http://"):]
    return normalized


def mask_endpoint(url):
    """日志里隐藏 WS 地址中的 token。"""
    text = str(url or "")
    if "token=" not in text:
        return text
    head, _, _tail = text.partition("token=")
    return f"{head}token=***"


class ServerClient:
    def __init__(self):
        self.devices_cache = []  # 订阅广播维护的设备列表快照
        self.cache_ts = 0  # 快照最近一次更新时间；WS 断开且快照过期后回退 HTTP
        self.ws_state = "off"  # off | connecting | open
        self._closed = False
        self._task = None  # WS 订阅任务（自带重连循环）
        self._session = None
        self._reconnect_delay = 1.0
        self._auth_warned = False  # 401 只提示一次，避免重连刷屏
        self._connect_fails = 0  # 连续握手失败次数

    # ---- 基础 ----

    @property
    def base_url(self):
        return normalize_scheme(str(config.get("server_url") or "").strip().rstrip("/"))

    @property
    def token(self):
        # 统一 Token：插件、App 与服务端共用同一个值
        return str(config.get("token") or "")

    @property
    def ws_url(self):
        return to_ws_url(self.base_url) + "/ws/plugin?token=" + quote(self.token, safe="")

    def headers(self):
        return {
            "Authorization": f"Bearer {self.token}",
            "content-type": "application/json",
        }

    async def _get_session(self):
        if self._session is None or self._session.closed:
            self._session = aiohttp.ClientSession()
        return self._session

    async def _fetch(self, path, method="GET", timeout_ms=15000, body=None):
        session = await self._get_session()
        kwargs = {
            "headers": self.headers(),
            "timeout": aiohttp.ClientTimeout(total=timeout_ms / 1000),
        }
        if body is not None:
            kwargs["json"] = body
        return await session.request(method, self.base_url + path, **kwargs)

    async def request(self, path, method="GET", timeout_ms=15000, body=None):
        res = await self._fetch(path, method, timeout_ms, body)
        if res.status == 401:
            # 服务端轮换过 Token：先从本机服务端同步新值，只有真的变了才重试
            before = self.token
            tok = await self._sync_token_from_local()
            res.release()
            if tok and tok != before:
                res = await self._fetch(path, method, timeout_ms, body)
        try:
            data = await res.json(content_type=None)
        except Exception:
            data = None
        status = res.status
        res.release()
        if status >= 400:
            if status == 401:
                msg = "Token 校验失败：插件与服务端（以及 App）必须使用同一个统一 Token，请到面板检查"
            else:
                msg = (data or {}).get("error") or f"HTTP {status}"
            err = RuntimeError(msg)
            err.status = status
            err.data = data
            raise err
        return data

    async def _sync_token_from_local(self):
        """从本机服务端免授权读取统一 Token。

        服务端只接受回环来源，远程服务端的 Token 只能由用户手动配置。
        """
        base = self.base_url
        if not base:
            return ""
        try:
            host = urlparse(base).hostname or ""
        except Exception:
            return ""
        if not is_local_host(host):
            return ""
        session = await self._get_session()
        for cand in local_base_candidates(base):
            try:
                async with session.get(
                    cand + "/local/config", timeout=aiohttp.ClientTimeout(total=5)
                ) as res:
                    if res.status != 200:
                        continue
                    data = await res.json(content_type=None)
            except Exception:
                continue
            tok = str((data or {}).get("token") or "")
            if not tok:
                continue
            if tok != self.token:
                config.set("token", tok)
                config.save()
                logger.info(f"[Mugshot] Token 已失效，已从本机服务端自动同步新 Token（{cand}）")
            return tok
        return ""

    # ---- 查询 API ----

    async def get_health(self):
        return await self.request("/health")

    async def get_devices(self, force=False):
        # 优先取广播缓存的快照：WS 在线且缓存未过期时才信任；
        # 断线或缓存太旧（WS 半开时不会收到关闭事件）都回退 HTTP，避免列表一直停在旧状态
        if not force:
            age = self._now_ms() - self.cache_ts
            usable = (self.ws_state == "open" and age < CACHE_MAX_AGE_MS) or age < 30_000
            if usable and self.devices_cache:
                return {"devices": self.devices_cache, "count": len(self.devices_cache), "cached": True}
        data = await self.request("/devices")
        self._apply_snapshot_list((data or {}).get("devices") or [])
        return data

    async def get_status(self, device, fresh=True):
        q = {"device": str(device or ""), "fresh": "1" if fresh else "0"}
        timeout_ms = int(config.get("fresh_timeout_ms") or 8000)
        if fresh:
            q["timeout_ms"] = str(timeout_ms)
            if device:
                logger.debug(f"[Mugshot] 请求设备 {device} 新鲜状态（fresh=1）")
        data = await self.request(f"/status?{urlencode(q)}", timeout_ms=timeout_ms + 10000)
        if isinstance(data, dict) and data.get("device"):
            self._apply_device_snapshot(data["device"])
        return data

    async def request_measure(self, device, kind, timeout_ms=130000):
        """让服务端下发测量命令（heart_rate / blood_pressure / spo2），等设备测完自动上报后返回。

        测量本身可能耗时一两分钟（手表要实际测一次），因此 HTTP 超时比普通查询长。
        """
        body = {"device": str(device or ""), "measure": str(kind or "")}
        if timeout_ms:
            body["timeout_ms"] = int(timeout_ms)
        data = await self.request("/measure", method="POST", body=body, timeout_ms=int(timeout_ms) + 15000)
        if isinstance(data, dict) and data.get("device"):
            self._apply_device_snapshot(data["device"])
        return data

    # ---- WebSocket 订阅 ----

    async def start_ws(self):
        # 插件重载后模块可能复用，close() 置过的 _closed 需要在这里复位
        self._closed = False
        if self._task and not self._task.done():
            return
        if not self.token:
            logger.warning("[Mugshot] 未配置 token，跳过 WebSocket 订阅（HTTP 查询仍可用）")
            return
        self._task = asyncio.create_task(self._ws_loop())

    async def _ws_loop(self):
        """订阅循环：连接 -> 收广播 -> 断线后同步 Token 并指数退避重连。"""
        while not self._closed:
            self.ws_state = "connecting"
            try:
                session = await self._get_session()
                ws = await asyncio.wait_for(
                    session.ws_connect(self.ws_url, heartbeat=30), timeout=CONNECT_TIMEOUT
                )
                self.ws_state = "open"
                self._reconnect_delay = 1.0
                self._auth_warned = False
                self._connect_fails = 0
                logger.info("[Mugshot] 已连接 mugshot-server WebSocket 订阅")
                # 服务端只在有设备时推 hello；主动拉一次列表，保证重连后列表与在线状态立即对齐
                asyncio.create_task(self._pull_devices())
                async for msg in ws:
                    if msg.type == aiohttp.WSMsgType.TEXT:
                        self._handle_text(msg.data)
                    elif msg.type in (aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.ERROR):
                        break
            except asyncio.CancelledError:
                raise
            except aiohttp.WSServerHandshakeError as err:
                if err.status == 401:
                    self._warn_auth()
                else:
                    logger.warning(f"[Mugshot] WebSocket 握手被拒绝：HTTP {err.status}")
                self._note_connect_failure()
            except asyncio.TimeoutError:
                logger.warning(f"[Mugshot] WebSocket 连接超时（{CONNECT_TIMEOUT}s），稍后重试")
                self._note_connect_failure()
            except Exception as err:
                logger.debug(f"[Mugshot] WebSocket 错误: {err}")
                self._note_connect_failure()
            finally:
                self.ws_state = "off"
            if self._closed:
                break
            # 鉴权失败时服务端会直接拒绝握手，这里先同步一次 Token 再安排重连，
            # 避免旧 Token 让每次重连都失败
            try:
                tok = await self._sync_token_from_local()
            except Exception:
                tok = ""
            if tok:
                self._reconnect_delay = 1.0
            delay = min(self._reconnect_delay, 300)
            self._reconnect_delay = min(self._reconnect_delay * 2, 300)
            await asyncio.sleep(delay)

    async def _pull_devices(self):
        try:
            await self.get_devices(force=True)
        except Exception as err:
            logger.debug(f"[Mugshot] 重连后拉取设备列表失败: {err}")

    def _warn_auth(self):
        if self._auth_warned:
            return
        self._auth_warned = True
        logger.warning("[Mugshot] WebSocket 订阅被拒绝（401）：插件 Token 与服务端不一致，请到面板填写统一 Token")

    def _note_connect_failure(self):
        """记录握手前失败次数；连续失败时给出一次提示，避免地址/Token 配错只在 debug 日志里无声循环。"""
        self._connect_fails += 1
        if self._connect_fails == 3 and not self._auth_warned:
            self._auth_warned = True
            logger.warning("[Mugshot] WebSocket 连续 3 次连不上：请检查面板中的服务端地址与 Token（HTTP 查询仍可用）")

    def _handle_text(self, text):
        try:
            msg = json.loads(text)
        except Exception as err:
            logger.debug(f"[Mugshot] WebSocket 消息解析失败: {err}")
            return
        if not isinstance(msg, dict) or msg.get("type") not in DEVICE_EVENTS:
            return
        data = msg.get("data") or {}
        kind = msg.get("type")
        if kind == "hello":
            self._apply_snapshot_list(data.get("devices") or [])
        elif kind == "device_online" and data.get("device"):
            # 上线事件：online 必然为 true（事件名即权威），避免广播对象缺 online 字段时缓存停留 false
            device = dict(data["device"])
            device["online"] = True
            self._apply_device_snapshot(device)
        elif kind == "device_update" and data.get("device"):
            self._apply_device_snapshot(data["device"])
            logger.debug(f"[Mugshot] 收到设备上报更新 {data['device'].get('device_name') or data['device'].get('device_id')}")
        elif kind == "device_removed":
            # 管理端移除/删除设备：直接丢弃缓存条目，避免列表里继续显示
            if data.get("device_id"):
                self.devices_cache = [i for i in self.devices_cache if i.get("device_id") != data["device_id"]]
        elif kind == "device_offline":
            if data.get("device"):
                device = dict(data["device"])
                device["online"] = False
                self._apply_device_snapshot(device)
            if data.get("device_id"):
                for item in self.devices_cache:
                    if item.get("device_id") == data["device_id"]:
                        item["online"] = False
        self.cache_ts = self._now_ms()

    @staticmethod
    def _now_ms():
        return int(time.time() * 1000)

    def _apply_snapshot_list(self, devices):
        self.devices_cache = list(devices or [])
        self.cache_ts = self._now_ms()

    def _apply_device_snapshot(self, device):
        device_id = device.get("device_id")
        for idx, item in enumerate(self.devices_cache):
            if item.get("device_id") == device_id:
                merged = dict(item)
                merged.update(device)
                self.devices_cache[idx] = merged
                break
        else:
            self.devices_cache.append(device)
        self.cache_ts = self._now_ms()

    async def close(self):
        self._closed = True
        if self._task and not self._task.done():
            self._task.cancel()
            try:
                await self._task
            except (asyncio.CancelledError, Exception):
                pass
        self._task = None
        self.ws_state = "off"
        if self._session and not self._session.closed:
            await self._session.close()
        self._session = None


# 模块级单例：插件卸载时由 terminate() 关闭
client = ServerClient()
