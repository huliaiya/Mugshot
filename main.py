"""Mugshot —— AstrBot 插件入口。

指令组 `/mugshot`（云崽版 `#<别名><动作>` 的移植），所有卡片回复走 html_render 渲染成图片，
渲染失败自动降级为纯文本；同时注册 11 个 LLM 工具（见 model/tools.py）供大模型直接调用，其中 mugshot_send_card 可让模型自己出图发图。
"""

import asyncio
import math
import os
import re
import time

import astrbot.api.message_components as Comp
from astrbot.api import AstrBotConfig, logger
from astrbot.api.event import AstrMessageEvent, filter
from astrbot.api.star import Context, Star

try:  # 4.x 不同小版本导出位置略有差异，拿不到就退回 chain_result
    from astrbot.api.event import MessageChain
except Exception:  # pragma: no cover
    MessageChain = None

from .model import backdrop
from .model.config import COMMAND_GROUP
from .model.config import config as plugin_config
from .model.format import (
    all_status_view,
    format_short_time,
    format_time,
    format_uptime,
    list_view,
    plugin_footer,
    sort_devices_by_usage,
    status_view,
    usage_view,
)
from .model import tools as tools_module
from .model.server import client as server
from .model.tools import build_tools
from .model.updater import check_for_update, update_log, update_plugin

TEMPLATE_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "resources", "html")

# 按钮回调统一用一个 action id，具体动作放在回调数据里（data 必须是 JSON 可序列化的）。
BUTTON_ACTION = "mugshot_action"

# 与云崽版 model/render.js 的 redactAddress 保持一致：渲染走的是远程文转图服务，
# 卡片里不暴露服务端地址 / 域名。
ADDRESS_PATTERNS = (
    re.compile(r"https?://[^\s\"'<>)\]]+"),
    re.compile(r"\b(?:[a-z][a-z0-9-]*\.)+(?:com|cn|net|org|io|xyz|top|dev|me)(?::\d{1,5})?\b", re.IGNORECASE),
    re.compile(r"(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?"),
)

_templates: dict[str, str] = {}

# 文转图服务的单次渲染上限：AstrBot 默认没有硬超时，远端卡住会让指令一直挂着不返回
RENDER_TIMEOUT_SEC = 25

# 让 AstrBot 跳过 Shiki 运行时注入的标记（模板里带上这个脚本 id 即不再注入）
SHIKI_MARKER = '<script id="astrbot-t2i-shiki-runtime"></script>'

# 云崽风格的别名指令：#<别名><动作>。动作顺序与云崽版一致（长动作在前，避免「更新」抢匹配「更新日志」）
ALIAS_ACTIONS = "用过什么|更新日志|在干嘛|详情|查看|列表|状态|更新|帮助"
ALIAS_RE = re.compile(rf"^#([^\s]+?)({ALIAS_ACTIONS})([\s\S]*)$")

# fresh 冷却表：按发送者记录上一次触发实时上报的时间，跨消息生效。
_fresh_cooldown: dict[str, int] = {}


def redact_address(text: str) -> str:
    out = str(text)
    for pattern in ADDRESS_PATTERNS:
        out = pattern.sub("[地址已隐藏]", out)
    return out


def redact_data(value):
    if isinstance(value, str):
        return redact_address(value)
    if isinstance(value, list):
        return [redact_data(item) for item in value]
    if isinstance(value, dict):
        return {key: redact_data(item) for key, item in value.items()}
    return value


def load_template(name: str) -> str:
    if name not in _templates:
        path = os.path.join(TEMPLATE_DIR, f"{name}.html")
        with open(path, encoding="utf-8") as fp:
            html = fp.read()
        # AstrBot 的 html_render 走远程文转图服务，默认会往模板里注入约 1.2MB 的 Shiki
        # 运行时脚本（astrbot/core/utils/t2i/network_strategy.py 的 inject_shiki_runtime）。
        # 卡片模板不做代码高亮，带上这个标记即可跳过注入，渲染请求体积从 1MB+ 降到几十 KB。
        if SHIKI_MARKER not in html:
            html = html.replace("</body>", f"{SHIKI_MARKER}\n</body>", 1) if "</body>" in html else html + SHIKI_MARKER
        _templates[name] = html
    return _templates[name]


def cmd(action: str) -> str:
    return f"/{COMMAND_GROUP} {action}"


def alias_list() -> list[str]:
    """配置里的别名列表（逗号或空格分隔）；未配置时返回空列表。"""
    raw = str(plugin_config.get("command_alias") or "")
    return [item for item in re.split(r"[,，\s]+", raw) if item]


def now_ms() -> int:
    return int(time.time() * 1000)


def fresh_cooldown_remain(sender_id: str) -> int:
    """返回剩余冷却毫秒数；不在冷却中则记录本次触发并返回 0。"""
    cooldown = int(plugin_config.get("fresh_cooldown_ms") or 10000)
    now = now_ms()
    last = _fresh_cooldown.get(sender_id) or 0
    remain = cooldown - (now - last)
    if remain > 0:
        return remain
    _fresh_cooldown[sender_id] = now
    if len(_fresh_cooldown) > 500:
        for key in [k for k, ts in _fresh_cooldown.items() if now - ts > cooldown]:
            _fresh_cooldown.pop(key, None)
    return 0


@filter.command_group(COMMAND_GROUP)
def mugshot():
    """Mugshot 设备状态远程查看"""


class MugshotPlugin(Star):
    def __init__(self, context: Context, config: AstrBotConfig | None = None):
        super().__init__(context, config)
        plugin_config.bind(config)
        # 工具与指令共用同一套渲染管线：把本插件的 html_render 交给工具侧调用
        tools_module.bind_card_renderer(self.render_card, self._send_image)
        self.context.add_llm_tools(*build_tools())
        self._tasks: list[asyncio.Task] = []

    async def initialize(self):
        backdrop.start(logger)
        await server.start_ws()
        if plugin_config.get("auto_update_check"):
            self._tasks.append(asyncio.create_task(self._auto_update_check()))

    async def terminate(self):
        for task in self._tasks:
            task.cancel()
        self._tasks.clear()
        backdrop.stop()
        await server.close()

    async def _auto_update_check(self):
        await asyncio.sleep(20)
        try:
            info = await check_for_update()
            if info.get("updateAvailable"):
                logger.info(f"[Mugshot] 插件有新版本：{info['current']} -> {info['latest']}")
        except Exception as err:  # 更新检查失败不影响插件使用
            logger.debug(f"[Mugshot] 更新检查失败：{err}")
        try:
            await server.get_health()
        except Exception as err:
            logger.warning(f"[Mugshot] mugshot-server 不可达（{err}）")

    # ---------- 渲染与发送 ----------

    async def _send_image(self, event, image: str):
        """把渲染好的图片主动发到当前会话（LLM 工具调用路径用，不走指令返回值）。"""
        comp = Comp.Image.fromURL(image) if image.startswith("http") else Comp.Image.fromFileSystem(image)
        if MessageChain is not None:
            await event.send(MessageChain([comp]))
        else:
            await event.send(event.chain_result([comp]))

    async def render_card(self, view: str, device: str = "", fresh: bool = False, umo: str = "") -> tuple[str, str]:
        """给 LLM 工具复用：按视图组装数据并渲染成图片，返回 (图片地址, 纯文本摘要)。

        与 `/mugshot` 指令共用模板、脱敏和页脚，保证「AI 自己出的图」与指令出图完全一致。
        view 取值：devices（设备列表）/ allstatus（全部状态）/ status（单台状态）/ usage（24h 使用）。
        """
        view = (view or "devices").strip().lower()
        tpl = view
        if view == "devices":
            resp = await server.get_devices()
            devices = sort_devices_by_usage(resp.get("devices") or [])
            if not devices:
                raise RuntimeError("目前没有任何设备接入")
            rows = [list_view(d) for d in devices]
            data = {
                "title": "Mugshot 设备列表",
                "count": len(rows),
                "onlineCount": sum(1 for row in rows if row["online"]),
                "devices": rows,
            }
            summary = f"共 {len(rows)} 台设备（在线 {data['onlineCount']} 台）：" + "、".join(
                f"{row['device_name']}{'[在线]' if row['online'] else '[离线]'}" for row in rows
            )
        elif view == "allstatus":
            resp = await server.get_devices()
            devices = list(resp.get("devices") or [])
            if not devices:
                raise RuntimeError("目前没有任何设备接入")
            if fresh:
                await self._refresh_online_devices(devices)
            rows = [all_status_view(d) for d in sort_devices_by_usage(devices)]
            data = {
                "title": "全部设备当前状态" if fresh else "全部设备状态",
                "count": len(rows),
                "onlineCount": sum(1 for row in rows if row["online"]),
                "hint": "数据来自设备上报快照" if not fresh else "已触发在线设备实时上报",
                "devices": rows,
            }
            summary = "\n".join(
                f"- {row['device_name']}：{'在线' if row['online'] else '离线'}，正在使用 {row.get('foreground_app') or '无数据'}"
                for row in rows
            )
        elif view == "status":
            if not device:
                raise RuntimeError("status 视图需要提供 device（设备名称或 ID）")
            resp = await server.get_status(device, bool(fresh))
            data = status_view(resp)
            data["title"] = "设备当前状态"
            summary = (
                f"{data.get('device_name', device)}："
                f"{'在线' if data.get('online') else '离线'}，"
                f"正在使用 {data.get('foreground_app') or '无数据'}，"
                f"电量 {data.get('battery_text') or '-'}，网络 {data.get('network') or '-'}"
            )
        elif view == "usage":
            resp = await server.get_devices()
            devices = resp.get("devices") or []
            if not devices:
                raise RuntimeError("目前没有任何设备接入")
            rows = [usage_view(d) for d in devices]
            data = {
                "title": "24 小时使用统计",
                "count": len(rows),
                "hint": "统计窗口为最近 24 小时，数据来自设备最近一次上报",
                "devices": rows,
                "time": format_short_time(now_ms()),
            }
            summary = "\n".join(
                f"- {row['device_name']}："
                + ("、".join(f"{app['app']} {app['time']}" for app in row["apps"]) if row["has_data"] else "暂无记录")
                for row in rows
            )
        else:
            raise RuntimeError(f"不支持的视图 {view}，可选 devices / allstatus / status / usage")

        data["server"] = plugin_footer()
        data["backdrop"] = backdrop.get_backdrop()
        kwargs = {"umo": umo} if umo else {}
        image = await asyncio.wait_for(
            self.html_render(load_template(tpl), redact_data(data), return_url=True, **kwargs),
            timeout=RENDER_TIMEOUT_SEC,
        )
        return image, redact_address(summary)

    async def _send(self, event, tpl, data, fallback, rows=None):
        started = time.monotonic()
        try:
            image = await asyncio.wait_for(
                self.html_render(
                    load_template(tpl),
                    redact_data(data),
                    return_url=True,
                    umo=event.unified_msg_origin,
                ),
                timeout=RENDER_TIMEOUT_SEC,
            )
            logger.info(f"[Mugshot] 渲染 {tpl} 用时 {time.monotonic() - started:.1f}s")
            chain = [Comp.Image.fromURL(image) if image.startswith("http") else Comp.Image.fromFileSystem(image)]
            if rows:
                chain.extend(rows)
            return event.chain_result(chain)
        except Exception as err:
            logger.warning(f"[Mugshot] 渲染 {tpl} 失败，降级为纯文本：{err}")
            title, text = fallback
            return event.plain_result(f"【Mugshot】{title}\n{redact_address(text)}")

    async def _render_error(self, event, title, message):
        logger.warning(f"[Mugshot] {title}：{message}")
        data = {
            "title": f"Mugshot · {title}",
            "message": message,
            "hint": f"可发送 {cmd('状态')} 检查服务端连通性，或联系管理员检查 mugshot-server。",
            "time": format_time(now_ms()),
            "server": plugin_footer(),
            "backdrop": backdrop.get_backdrop(),
        }
        return await self._send(event, "error", data, (title, message))

    def _button_rows(self, buttons, fallback_text):
        per_row = min(max(int(plugin_config.get("device_btn_per_row") or 5), 1), 10)
        rows = []
        for index in range(0, len(buttons), per_row):
            if len(rows) >= 5:
                break
            rows.append(
                Comp.ActionRow(
                    buttons=buttons[index : index + per_row],
                    action_timeout=60,
                    fallback_text=fallback_text,
                )
            )
        return rows

    @staticmethod
    def _button(label, action, device=""):
        return Comp.Button(
            id=BUTTON_ACTION,
            label=label,
            action=Comp.Button.CallbackAction(data={"action": action, "device": device}),
            style=Comp.Button.Style.PRIMARY,
        )

    # ---------- 指令 ----------

    @mugshot.command("帮助")
    async def help(self, event: AstrMessageEvent):
        yield await self._help(event)

    async def _help(self, event):
        data = {
            "title": "Mugshot 指令帮助",
            "server": plugin_footer(),
            "backdrop": backdrop.get_backdrop(),
            "groups": [
                {
                    "name": "设备查询",
                    "list": [
                        {"cmd": cmd("列表"), "desc": "查看所有已接入设备（紧凑列表，在线状态/最后上报）"},
                        {"cmd": cmd("在干嘛"), "desc": "全部设备此刻在干嘛：实时刷新每台设备的状态、正在使用的软件等"},
                        {"cmd": f"{cmd('查看')} [设备名]", "desc": "带设备名看单台实时状态；不带设备名看全部设备快照"},
                        {"cmd": f"{cmd('详情')} [设备名]", "desc": "查看设备完整字段与最近上报记录"},
                        {"cmd": cmd("用过什么"), "desc": "最近 24 小时各设备用过的软件及时长"},
                    ],
                },
                {
                    "name": "系统维护",
                    "list": [
                        {"cmd": cmd("状态"), "desc": "服务端健康状态与版本"},
                        {"cmd": cmd("更新"), "desc": "检查插件更新（仅管理员）"},
                        {"cmd": cmd("更新日志"), "desc": "查看插件最近提交记录"},
                    ],
                },
            ],
        }
        aliases = alias_list()
        if aliases:
            data["groups"].append(
                {
                    "name": "别名指令",
                    "list": [
                        {
                            "cmd": f"#{alias}<动作>",
                            "desc": f"与 {cmd('帮助')} 等价，例如 #{alias}查看 我的手机",
                        }
                        for alias in aliases
                    ],
                }
            )
        text = "\n\n".join(
            f"{group['name']}：\n" + "\n".join(f"{item['cmd']}  {item['desc']}" for item in group["list"])
            for group in data["groups"]
        )
        return await self._send(event, "help", data, ("Mugshot 帮助渲染失败", f"{data['title']}\n{text}"))

    @mugshot.command("列表")
    async def device_list(self, event: AstrMessageEvent):
        yield await self._device_list(event)

    @mugshot.command("在干嘛")
    async def all_doing(self, event: AstrMessageEvent):
        yield await self._render_all_devices(event, live=True)

    @mugshot.command("查看")
    async def view_device(self, event: AstrMessageEvent):
        name = self._command_arg(event)
        if not name:
            yield await self._render_all_devices(event, live=False)
            return
        yield await self._query_and_render(event, name, True, "status", "设备当前状态")

    @mugshot.command("详情")
    async def device_detail(self, event: AstrMessageEvent):
        name = self._command_arg(event)
        if not name:
            yield await self._render_all_devices(event, live=bool(plugin_config.get("detail_fresh")))
            return
        yield await self._query_and_render(
            event, name, bool(plugin_config.get("detail_fresh")), "detail", "设备详情"
        )

    @mugshot.command("用过什么")
    async def usage_stats(self, event: AstrMessageEvent):
        yield await self._usage_stats(event)

    @mugshot.command("状态")
    async def server_status(self, event: AstrMessageEvent):
        yield await self._server_status(event)

    @filter.permission_type(filter.PermissionType.ADMIN)
    @mugshot.command("更新")
    async def plugin_update(self, event: AstrMessageEvent):
        yield await self._plugin_update(event)

    @mugshot.command("更新日志")
    async def plugin_update_log(self, event: AstrMessageEvent):
        yield await self._update_log(event)

    async def _update_log(self, event):
        try:
            items = await update_log(10)
        except Exception as err:
            return await self._render_error(event, "更新日志获取失败", str(err))
        if not items:
            return await self._render_error(
                event, "无法读取更新日志", "未能获取远端提交记录（GitHub API 与本地 git 均不可用）"
            )
        lines = [f"{item['sha']} {item['time']} {item['message']}" for item in items]
        return event.plain_result("【Mugshot】插件最近提交：\n" + "\n".join(lines))

    @filter.button_action(BUTTON_ACTION)
    async def on_button(self, event: AstrMessageEvent):
        interaction = event.get_button_interaction()
        payload = interaction.data if interaction and isinstance(interaction.data, dict) else {}
        action = str(payload.get("action") or "view")
        device = str(payload.get("device") or "")
        if action == "list":
            yield await self._device_list(event)
        elif action == "usage":
            yield await self._usage_stats(event)
        elif not device:
            yield await self._device_list(event)
        elif action == "detail":
            yield await self._query_and_render(
                event, device, bool(plugin_config.get("detail_fresh")), "detail", "设备详情"
            )
        else:
            yield await self._query_and_render(event, device, True, "status", "设备当前状态")

    @filter.regex(ALIAS_RE)
    async def alias_dispatch(self, event: AstrMessageEvent):
        """云崽风格别名指令：`#<别名><动作> [设备名]`，别名在插件配置 command_alias 里填。

        正则过滤器不受唤醒前缀约束，所以 `#群主查看` 这类不带唤醒词的写法也能命中；
        别名未配置或前缀不匹配时直接返回，不影响其他插件。
        """
        aliases = alias_list()
        if not aliases:
            return
        match = ALIAS_RE.match(str(event.get_message_str() or "").strip())
        if not match:
            return
        prefix, action = match.group(1), match.group(2)
        if prefix not in aliases:
            return
        arg = (match.group(3) or "").strip()

        if action == "帮助":
            yield await self._help(event)
        elif action == "列表":
            yield await self._device_list(event)
        elif action == "在干嘛":
            yield await self._render_all_devices(event, live=True)
        elif action == "查看":
            if arg:
                yield await self._query_and_render(event, arg, True, "status", "设备当前状态")
            else:
                yield await self._render_all_devices(event, live=False)
        elif action == "详情":
            fresh = bool(plugin_config.get("detail_fresh"))
            if arg:
                yield await self._query_and_render(event, arg, fresh, "detail", "设备详情")
            else:
                yield await self._render_all_devices(event, live=fresh)
        elif action == "用过什么":
            yield await self._usage_stats(event)
        elif action == "状态":
            yield await self._server_status(event)
        elif action == "更新日志":
            yield await self._update_log(event)
        elif action == "更新":
            if not event.is_admin():
                yield await self._render_error(event, "权限不足", "仅管理员可使用更新指令")
            else:
                yield await self._plugin_update(event)

    # ---------- 具体实现 ----------

    @staticmethod
    def _command_arg(event) -> str:
        """取设备名：指令组名与子指令名各占一个 token，其余文本整体作为参数。"""
        parts = re.sub(r"\s+", " ", str(event.message_str or "").strip()).split(" ", 2)
        return parts[2].strip() if len(parts) > 2 else ""

    async def _device_list(self, event):
        try:
            resp = await server.get_devices()
        except Exception as err:
            return await self._render_error(event, "设备列表获取失败", str(err))
        devices = sort_devices_by_usage(resp.get("devices") or [])
        rows = [list_view(device) for device in devices]
        if not rows:
            return await self._render_error(
                event, "暂无设备", "还没有任何 Android 设备接入。请先在手机上安装 Mugshot App 并完成配置。"
            )
        data = {
            "title": "Mugshot 设备列表",
            "count": len(rows),
            "onlineCount": sum(1 for row in rows if row["online"]),
            "devices": rows,
            "server": plugin_footer(),
            "backdrop": backdrop.get_backdrop(),
        }
        buttons = [self._button(row["device_name"], "view", row["device_name"]) for row in rows]
        fallback = "\n".join(
            f"{'[在线]' if row['online'] else '[离线]'} {row['device_name']}（最后上报 {row['last_report_short']}）"
            for row in rows
        )
        return await self._send(
            event,
            "devices",
            data,
            ("设备列表渲染失败", f"共 {len(rows)} 台设备：\n{fallback}"),
            rows=self._button_rows(buttons, f"发送 {cmd('查看')} <设备名> 查看单台设备"),
        )

    async def _refresh_online_devices(self, devices):
        """并发触发在线设备的一次实时上报，拿到新快照后原地合并。"""
        online = [device for device in devices if device.get("online")]
        if not online:
            return {"live": 0, "degraded": 0}
        results = await asyncio.gather(
            *(server.get_status(device.get("device_name") or device.get("device_id"), True) for device in online),
            return_exceptions=True,
        )
        live = degraded = 0
        for result in results:
            if isinstance(result, Exception) or not (isinstance(result, dict) and result.get("device")):
                degraded += 1
                continue
            if result.get("data_source") == "live":
                live += 1
            else:
                degraded += 1
            fresh = result["device"]
            for index, item in enumerate(devices):
                if item.get("device_id") == fresh.get("device_id"):
                    merged = dict(item)
                    merged.update(fresh)
                    devices[index] = merged
                    break
        return {"live": live, "degraded": degraded}

    async def _render_all_devices(self, event, live):
        try:
            resp = await server.get_devices()
        except Exception as err:
            return await self._render_error(event, "设备列表获取失败", str(err))
        devices = list(resp.get("devices") or [])
        if not devices:
            return await self._render_error(
                event, "暂无设备", "还没有任何 Android 设备接入，请先安装并配置 Mugshot App。"
            )

        cooldown_note = ""
        refresh = None
        if live:
            remain = fresh_cooldown_remain(event.get_sender_id())
            if remain > 0:
                cooldown_note = f"实时刷新冷却中（{math.ceil(remain / 1000)} 秒），以下为最近快照"
            else:
                refresh = await self._refresh_online_devices(devices)

        rows = [all_status_view(device) for device in sort_devices_by_usage(devices)]
        live_hint = "已实时刷新各设备上报；单台可发 /mugshot 查看 <设备名>"
        if refresh and refresh["degraded"] > 0:
            live_hint = (
                f"已触发实时上报，{refresh['degraded']} 台未实时返回（冷却中或响应超时），"
                "已展示最近数据；单台可发 /mugshot 查看 <设备名>"
            )
        data = {
            "title": "全部设备当前状态" if live else "全部设备状态",
            "count": len(rows),
            "onlineCount": sum(1 for row in rows if row["online"]),
            "hint": cooldown_note or (live_hint if live else f"数据来自设备上报快照；实时刷新请发 {cmd('在干嘛')}"),
            "devices": rows,
            "server": plugin_footer(),
            "backdrop": backdrop.get_backdrop(),
        }
        buttons = [self._button(row["device_name"], "view", row["device_name"]) for row in rows]
        fallback = "\n".join(f"{'[在线]' if row['online'] else '[离线]'} {row['device_name']}" for row in rows)
        return await self._send(
            event,
            "allstatus",
            data,
            (f"{data['title']}渲染失败", f"共 {len(rows)} 台设备：\n{fallback}"),
            rows=self._button_rows(buttons, f"发送 {cmd('查看')} <设备名> 查看单台设备"),
        )

    async def _query_and_render(self, event, name, fresh, tpl, title):
        cooldown_note = ""
        use_fresh = bool(fresh)
        if use_fresh:
            remain = fresh_cooldown_remain(event.get_sender_id())
            if remain > 0:
                use_fresh = False
                cooldown_note = f"请求过于频繁（{math.ceil(remain / 1000)} 秒冷却内），本次展示缓存数据"
        try:
            resp = await server.get_status(name, use_fresh)
        except Exception as err:
            return await self._render_error(event, "查询失败", str(err))
        data = status_view(resp)
        data["title"] = title
        if cooldown_note and not data.get("note"):
            data["note"] = cooldown_note
        data["server"] = plugin_footer()
        data["backdrop"] = backdrop.get_backdrop()
        buttons = [
            self._button("实时刷新", "view", name),
            self._button("详情", "detail", name),
            self._button("设备列表", "list"),
        ]
        fallback = f"{data.get('device_name', name)}：{data.get('foreground_app') or '无数据'}"
        return await self._send(
            event,
            tpl,
            data,
            (f"{title}渲染失败", fallback),
            rows=self._button_rows(buttons, f"发送 {cmd('查看')} <设备名> 重新查询"),
        )

    async def _usage_stats(self, event):
        try:
            resp = await server.get_devices()
        except Exception as err:
            return await self._render_error(event, "设备列表获取失败", str(err))
        devices = resp.get("devices") or []
        if not devices:
            return await self._render_error(
                event, "暂无设备", "还没有任何 Android 设备接入，请先安装并配置 Mugshot App。"
            )
        rows = [usage_view(device) for device in devices]
        data = {
            "title": "24 小时使用统计",
            "count": len(rows),
            "hint": "统计窗口为最近 24 小时，数据来自设备最近一次上报；需新版 App 并授予「使用情况访问权限」",
            "devices": rows,
            "server": plugin_footer(),
            "time": format_short_time(now_ms()),
            "backdrop": backdrop.get_backdrop(),
        }
        fallback = "\n".join(
            f"{row['device_name']}："
            + ("、".join(f"{app['app']} {app['time']}" for app in row["apps"]) if row["has_data"] else "暂无记录")
            for row in rows
        )
        return await self._send(event, "usage", data, ("使用统计渲染失败", fallback))

    async def _server_status(self, event):
        try:
            health = await server.get_health()
        except Exception as err:
            return await self._render_error(
                event, "服务端不可达", f"{err}\n请检查插件配置中的 server_url。"
            )
        version_info = None
        try:
            version_info = await check_for_update()
        except Exception:
            version_info = None
        rows = [
            {"label": "服务端地址", "value": plugin_config.get("server_url")},
            {"label": "服务端版本", "value": f"{health.get('version') or '未知'}（go {health.get('go') or '-'}）"},
            {"label": "运行时长", "value": format_uptime(health.get("uptime_sec"))},
            {"label": "在线设备", "value": f"{health.get('devices_online') or 0} / {health.get('devices_total') or 0}"},
            {"label": "插件提交", "value": version_info["current"] if version_info else "-"},
        ]
        update_row = {"label": "可用更新", "value": "检查失败"}
        if version_info:
            if version_info.get("updateAvailable"):
                update_row = {"label": "可用更新", "value": f"{version_info['latest']}（可更新）", "cls": "warn"}
            else:
                update_row = {"label": "可用更新", "value": "已是最新"}
        rows.append(update_row)
        data = {
            "title": "Mugshot 服务端状态",
            "rows": rows,
            "footer": "服务端状态",
            "server": plugin_footer(),
            "backdrop": backdrop.get_backdrop(),
        }
        fallback = (
            f"mugshot-server {health.get('version') or '未知'}，"
            f"在线设备 {health.get('devices_online') or 0}/{health.get('devices_total') or 0}"
        )
        return await self._send(event, "update", data, ("服务端状态渲染失败", fallback))

    async def _plugin_update(self, event):
        try:
            info = await check_for_update(force=True)
        except Exception as err:
            return await self._render_error(event, "更新检查失败", f"插件：{err}")
        if not info.get("updateAvailable"):
            return await self._send(
                event,
                "update",
                {
                    "title": "插件已是最新版本",
                    "message": f"当前 {info.get('current') or '未知'}，远端 {info.get('latest') or '未知'}",
                    "footer": "插件更新",
                    "server": plugin_footer(),
                    "backdrop": backdrop.get_backdrop(),
                },
                ("插件已是最新版本", f"当前 {info.get('current') or '未知'}"),
            )
        lines = [f"检查结果：插件 {info.get('current') or '未知'} → {info.get('latest') or '未知'}", ""]
        try:
            result = await update_plugin()
            lines.append(f"插件：{result['message']}")
        except Exception as err:
            lines.append(f"插件：更新失败（{err}）")
        return await self._send(
            event,
            "update",
            {
                "title": "插件更新结果",
                "message": "\n".join(lines),
                "footer": "插件更新",
                "server": plugin_footer(),
                "backdrop": backdrop.get_backdrop(),
            },
            ("插件更新结果", "\n".join(lines)),
        )
