"""供大模型直接调用的工具（FunctionTool）。

大部分工具把设备数据以纯文本返回给模型，由模型组织回答；
mugshot_send_card 则可直接调用指令同一套渲染管线出图并主动发到当前会话
（渲染能力由 main.py 通过 bind_card_renderer 注入，避免工具反向依赖插件实例）。
注册方式见 main.py：self.context.add_llm_tools(*build_tools())。
"""

import asyncio

from astrbot.api import FunctionTool, ToolExecResult
from astrbot.api.agents import AstrAgentContext, ContextWrapper
from pydantic import Field
from pydantic.dataclasses import dataclass

from .format import (
    device_view,
    format_minutes,
    format_short_time,
    format_uptime,
    sort_devices_by_usage,
    status_view,
    usage_total_minutes,
    usage_view,
)
from .server import client as server

# 由 main.py 注入：渲染函数 (view, device, fresh, umo) -> (图片地址, 摘要)，
# 以及发送函数 (event, 图片地址) -> None。工具不直接依赖 Star 实例。
_card_renderer = None
_card_sender = None


def bind_card_renderer(render, sender=None):
    """把插件的 html_render 渲染与发图能力交给工具侧使用。"""
    global _card_renderer, _card_sender
    _card_renderer = render
    _card_sender = sender


@dataclass
class MugshotDevicesTool(FunctionTool[AstrAgentContext]):
    """列出所有已接入设备。"""

    name: str = "mugshot_list_devices"
    description: str = (
        "列出 Mugshot 平台上所有已接入的 Android 设备及其在线状态、型号、最后上报时间。"
        "当用户询问「有哪些设备」「我的手机/平板在不在」时调用。"
    )
    parameters: dict = Field(
        default_factory=lambda: {"type": "object", "properties": {}, "required": []}
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        try:
            resp = await server.get_devices()
        except Exception as err:
            return f"获取设备列表失败：{err}"
        devices = sort_devices_by_usage(resp.get("devices") or [])
        if not devices:
            return "目前没有任何设备接入。"
        lines = [f"共 {len(devices)} 台设备："]
        for d in devices:
            v = device_view(d)
            lines.append(
                f"- {v['device_name']}（{v['device_model']}，{v['device_id_short']}）："
                f"{'在线' if v['online'] else '离线'}，"
                f"最后上报 {v['last_report_ago']}，"
                f"24 小时使用 {format_minutes(usage_total_minutes(d))}"
            )
        return "\n".join(lines)


@dataclass
class MugshotDeviceStatusTool(FunctionTool[AstrAgentContext]):
    """查询单台设备的当前状态。"""

    name: str = "mugshot_device_status"
    description: str = (
        "查询某台 Mugshot 设备的当前状态：正在使用的应用、屏幕、电量、充电、网络、温度、手表数据等。"
        "当用户询问某台设备「在干嘛」「状态」「电量」「现在用什么」时调用。"
    )
    parameters: dict = Field(
        default_factory=lambda: {
            "type": "object",
            "properties": {
                "device": {
                    "type": "string",
                    "description": "设备名称或设备 ID，可用 mugshot_list_devices 查询。",
                },
                "fresh": {
                    "type": "boolean",
                    "description": "是否唤醒设备立即上报实时数据（较慢）。默认 false，使用最近一次上报。",
                },
            },
            "required": ["device"],
        }
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        device = str(kwargs.get("device") or "").strip()
        if not device:
            return "缺少参数 device（设备名称或设备 ID）。"
        try:
            resp = await server.get_status(device, bool(kwargs.get("fresh")))
        except Exception as err:
            return f"查询设备 {device} 失败：{err}"

        v = status_view(resp)
        lines = [
            f"设备：{v['device_name']}（{v['device_model']}，{v['device_id_short']}）",
            f"在线：{'是' if v['online'] else '否'}；最后心跳：{v['last_heartbeat_ago']}",
            f"正在使用：{v['foreground_app']}",
            f"屏幕：{v['screen']}；电量：{v['battery_text']}（{v['charging']}）；温度：{v['temp_text']}",
            f"网络：{v['network']}",
            f"后台应用：{v['background_text'] or '无'}",
            f"24 小时：{v['usage_detail_text'] or '无数据'}",
            f"数据来源：{v['source_text']}（{v['report_time']}）",
        ]
        if v.get("watch_on"):
            lines.append(f"手表：{v['watch_name']} {v['watch_state_text']}，{v['watch_line']}")
        if v.get("note"):
            lines.append(f"备注：{v['note']}")
        return "\n".join(lines)


@dataclass
class MugshotUsageTool(FunctionTool[AstrAgentContext]):
    """查询各设备 24 小时使用统计。"""

    name: str = "mugshot_usage_stats"
    description: str = (
        "查询各 Mugshot 设备最近 24 小时使用过的应用及时长。"
        "当用户询问「今天用手机干了什么」「用了多久」「哪些应用用得最多」时调用。"
    )
    parameters: dict = Field(
        default_factory=lambda: {"type": "object", "properties": {}, "required": []}
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        try:
            resp = await server.get_devices()
        except Exception as err:
            return f"获取设备列表失败：{err}"
        devices = sort_devices_by_usage(resp.get("devices") or [])
        if not devices:
            return "目前没有任何设备接入。"
        lines = []
        for d in devices:
            v = usage_view(d)
            if v["has_data"]:
                apps = "、".join(f"{a['app']} {a['time']}" for a in v["apps"])
                lines.append(f"- {v['device_name']}：合计 {v['total_text']}（{apps}）")
            else:
                lines.append(f"- {v['device_name']}：暂无记录")
        return "最近 24 小时使用统计：\n" + "\n".join(lines)


@dataclass
class MugshotServerHealthTool(FunctionTool[AstrAgentContext]):
    """查询服务端健康状态。"""

    name: str = "mugshot_server_health"
    description: str = (
        "查询 Mugshot 服务端健康状态：版本、运行时长、在线设备数。"
        "当用户询问服务端是否正常、服务端版本号时调用。"
    )
    parameters: dict = Field(
        default_factory=lambda: {"type": "object", "properties": {}, "required": []}
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        try:
            health = await server.get_health()
        except Exception as err:
            return f"服务端不可达：{err}"
        return (
            f"Mugshot 服务端：{'正常' if health.get('ok') else '异常'}；"
            f"版本 {health.get('version') or '未知'}（go {health.get('go') or '-'}）；"
            f"运行时长 {format_uptime(health.get('uptime_sec'))}；"
            f"在线设备 {health.get('devices_online') or 0}/{health.get('devices_total') or 0}"
        )


async def _measure(device: str, kind: str, label: str, value_key: str) -> str:
    """下发测量命令并把结果整理成纯文本；设备测完会自动上报，服务端等到结果才返回。"""
    if not device:
        return "缺少参数 device（设备名称或设备 ID）。"
    try:
        resp = await server.request_measure(device, kind)
    except Exception as err:
        return f"让设备 {device} 测量{label}失败：{err}"

    if not resp.get("ok") or resp.get("data_source") != "live":
        reason = resp.get("error") or resp.get("note") or "未收到本次测量结果"
        # 手表自己在后台测量/同步时通道会短暂被占，服务端此时会附带最近一次读数，
        # 直接展示给用户，比只回一句「失败」有用得多
        cached = resp.get("cached") or {}
        parts = []
        if cached.get("heart_rate"):
            parts.append(f"心率 {cached['heart_rate']} 次/分")
        if cached.get("blood_pressure"):
            parts.append(f"血压 {cached['blood_pressure']}")
        if cached.get("spo2"):
            parts.append(f"血氧 {cached['spo2']}%")
        if parts:
            when = format_short_time(cached.get("measured_at") or cached.get("at"))
            return (
                f"本次没能测到{label}：{reason}。\n"
                f"不过最近一次上报里就有读数：{'，'.join(parts)}（{when} 测得）。\n"
                f"手表常在后台自动测量，占用测量通道；稍等一两分钟再试通常就能测到新数据。"
            )
        return f"让设备 {device} 测量{label}失败：{reason}。没有取得本次新读数。"
    v = status_view(resp)
    lines = [f"设备：{v['device_name']}（{v['device_model']}，{v['device_id_short']}）"]
    if not v.get("watch_on"):
        lines.append("该设备没有绑定手表，无法测量。")
    elif not v.get("watch_connected"):
        lines.append("手表当前未连接，无法测量。")
    else:
        lines.append(f"手表：{v['watch_name']}，{label}：{v.get(value_key) or '无数据'}")
    lines.append(f"数据来源：{v['source_text']}（{v['report_time']}）")
    if v.get("note"):
        lines.append(f"备注：{v['note']}")
    return "\n".join(lines)


def _measure_params() -> dict:
    return {
        "type": "object",
        "properties": {
            "device": {
                "type": "string",
                "description": "设备名称或设备 ID，可用 mugshot_list_devices 查询。",
            }
        },
        "required": ["device"],
    }


@dataclass
class MugshotMeasureHeartRateTool(FunctionTool[AstrAgentContext]):
    """让设备的手表测一次心率。"""

    name: str = "mugshot_measure_heart_rate"
    description: str = (
        "让某台 Mugshot 设备连接的手表立即测量一次心率，测完设备会自动上报结果。"
        "当用户要求「测心率」「看看现在心跳多少」时调用。测量可能需要一两分钟；"
        "手表在后台自动测量/同步时会占住测量通道，设备端会自动排队等待，"
        "若最终仍没测到，返回内容里会带上服务端缓存的最近一次读数（要说明这是缓存值）。"
    )
    parameters: dict = Field(default_factory=_measure_params)

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        return await _measure(
            str(kwargs.get("device") or "").strip(), "heart_rate", "心率", "watch_heart_text"
        )


@dataclass
class MugshotMeasureBloodPressureTool(FunctionTool[AstrAgentContext]):
    """让设备的手表测一次血压。"""

    name: str = "mugshot_measure_blood_pressure"
    description: str = (
        "让某台 Mugshot 设备连接的手表立即测量一次血压，测完设备会自动上报结果。"
        "当用户要求「测血压」「量一下血压」时调用。测量可能需要一两分钟。"
    )
    parameters: dict = Field(default_factory=_measure_params)

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        return await _measure(
            str(kwargs.get("device") or "").strip(), "blood_pressure", "血压", "watch_bp_text"
        )


@dataclass
class MugshotMeasureSpo2Tool(FunctionTool[AstrAgentContext]):
    """让设备的手表测一次血氧。"""

    name: str = "mugshot_measure_spo2"
    description: str = (
        "让某台 Mugshot 设备连接的手表立即测量一次血氧饱和度，测完设备会自动上报结果。"
        "当用户要求「测血氧」「看看血氧多少」时调用。测量可能需要一两分钟。"
    )
    parameters: dict = Field(default_factory=_measure_params)

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        return await _measure(
            str(kwargs.get("device") or "").strip(), "spo2", "血氧", "watch_spo2_text"
        )


@dataclass
class MugshotRefreshDeviceTool(FunctionTool[AstrAgentContext]):
    """唤醒指定设备立即上报一次最新状态。"""

    name: str = "mugshot_refresh_device"
    description: str = (
        "让某台 Mugshot 设备立即向服务端上报一次最新状态（唤醒设备并等待其实时上报）。"
        "当用户要求「刷新一下手机」「让设备更新状态」「重新上报」时调用。"
        "设备离线时只能返回最近缓存，不保证拿到实时数据。"
    )
    parameters: dict = Field(
        default_factory=lambda: {
            "type": "object",
            "properties": {
                "device": {
                    "type": "string",
                    "description": "设备名称或设备 ID，可用 mugshot_list_devices 查询。",
                }
            },
            "required": ["device"],
        }
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        device = str(kwargs.get("device") or "").strip()
        if not device:
            return "缺少参数 device（设备名称或设备 ID）。"
        try:
            resp = await server.get_status(device, True)
        except Exception as err:
            return f"刷新设备 {device} 失败：{err}"

        v = status_view(resp)
        live = resp.get("data_source") == "live"
        lines = [
            f"设备：{v['device_name']}（{v['device_model']}，{v['device_id_short']}）",
            f"刷新结果：{'已实时上报' if live else '未拿到实时数据（' + (v.get('note') or '缓存或超时') + '）'}",
            f"在线：{'是' if v['online'] else '否'}；正在使用：{v['foreground_app']}",
            f"屏幕：{v['screen']}；电量：{v['battery_text']}（{v['charging']}）；网络：{v['network']}",
        ]
        if v.get("watch_on"):
            lines.append(f"手表：{v['watch_name']} {v['watch_state_text']}，{v['watch_line']}")
        lines.append(f"数据来源：{v['source_text']}（{v['report_time']}）")
        return "\n".join(lines)


@dataclass
class MugshotRefreshAllTool(FunctionTool[AstrAgentContext]):
    """唤醒所有在线设备立即上报一次。"""

    name: str = "mugshot_refresh_all"
    description: str = (
        "让所有在线的 Mugshot 设备立即向服务端上报一次最新状态，返回刷新后的设备概览。"
        "当用户要求「全部刷新」「刷新所有设备」「让所有手机上报」时调用。离线设备会跳过。"
    )
    parameters: dict = Field(
        default_factory=lambda: {"type": "object", "properties": {}, "required": []}
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        try:
            resp = await server.get_devices()
        except Exception as err:
            return f"获取设备列表失败：{err}"
        devices = sort_devices_by_usage(resp.get("devices") or [])
        if not devices:
            return "目前没有任何设备接入。"

        online = [d for d in devices if d.get("online")]
        if not online:
            lines = [f"共 {len(devices)} 台设备，当前全部离线，无需刷新。"]
            for d in devices:
                v = device_view(d)
                lines.append(f"- {v['device_name']}（{v['device_model']}）：离线，最后上报 {v['last_report_ago']}")
            return "\n".join(lines)

        results = await asyncio.gather(
            *(server.get_status(d.get("device_name") or d.get("device_id"), True) for d in online),
            return_exceptions=True,
        )
        live = degraded = 0
        refreshed = []
        for d, res in zip(online, results):
            if isinstance(res, Exception) or not (isinstance(res, dict) and res.get("device")):
                degraded += 1
                refreshed.append((d, None))
                continue
            if res.get("data_source") == "live":
                live += 1
            else:
                degraded += 1
            refreshed.append((d, res))

        lines = [
            f"共 {len(devices)} 台设备：在线 {len(online)} 台已触发上报，"
            f"{live} 台实时返回，{degraded} 台未实时返回（冷却 / 超时 / 离线）。"
        ]
        for d, res in refreshed:
            v = status_view(res) if res else device_view(d)
            online_now = bool(res and res.get("device", {}).get("online"))
            lines.append(
                f"- {v['device_name']}（{v['device_model']}）："
                f"{'在线' if online_now else '离线'}，正在使用 {v.get('foreground_app') or '无数据'}"
            )
        return "\n".join(lines)


@dataclass
class MugshotDeviceHistoryTool(FunctionTool[AstrAgentContext]):
    """查询单台设备最近上报历史。"""

    name: str = "mugshot_device_history"
    description: str = (
        "查询某台 Mugshot 设备最近的上报记录（时间、前台应用、屏幕、电量），用于回答"
        "「刚才用过什么」「最近在干嘛」。当用户询问单台设备的使用历史 / 轨迹时调用。"
    )
    parameters: dict = Field(
        default_factory=lambda: {
            "type": "object",
            "properties": {
                "device": {
                    "type": "string",
                    "description": "设备名称或设备 ID，可用 mugshot_list_devices 查询。",
                }
            },
            "required": ["device"],
        }
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        device = str(kwargs.get("device") or "").strip()
        if not device:
            return "缺少参数 device（设备名称或设备 ID）。"
        try:
            resp = await server.get_status(device, False)
        except Exception as err:
            return f"查询设备 {device} 历史失败：{err}"
        v = status_view(resp)
        lines = [f"设备：{v['device_name']}（{v['device_model']}）最近上报记录："]
        if not v.get("recent"):
            lines.append("暂无历史记录。")
            return "\n".join(lines)
        for h in v["recent"]:
            lines.append(f"- {h['time']}：{h['app']}（{h['screen']}，电量 {h['battery']}）")
        return "\n".join(lines)


@dataclass
class MugshotSendCardTool(FunctionTool[AstrAgentContext]):
    """把设备信息渲染成图片卡片，并直接发到当前会话。"""

    name: str = "mugshot_send_card"
    description: str = (
        "把 Mugshot 设备信息渲染成图片卡片，并直接发送到当前会话（与 /mugshot 指令出图一致）。"
        "view=devices 设备列表；allstatus 全部设备当前状态；status 单台设备状态（需 device）；"
        "usage 最近 24 小时使用统计。用户说「发张图」「出个图」「用卡片 / 图片看一下」时调用。"
        "调用后图片已由你直接发出，不要再让用户自己发指令。"
    )
    parameters: dict = Field(
        default_factory=lambda: {
            "type": "object",
            "properties": {
                "view": {
                    "type": "string",
                    "enum": ["devices", "allstatus", "status", "usage"],
                    "description": "卡片类型：devices 设备列表 / allstatus 全部设备状态 / status 单台状态 / usage 24 小时使用。",
                },
                "device": {
                    "type": "string",
                    "description": "设备名称或设备 ID，仅 view=status 时需要。",
                },
                "fresh": {
                    "type": "boolean",
                    "description": "是否先唤醒在线设备实时上报再出图（较慢，默认 false）。",
                },
            },
            "required": ["view"],
        }
    )

    async def call(self, context: ContextWrapper[AstrAgentContext], **kwargs) -> ToolExecResult:
        if _card_renderer is None:
            return "图片渲染未就绪（插件尚未初始化完成），请改用文本工具查询，或稍后重试。"
        view = str(kwargs.get("view") or "devices").strip().lower()
        device = str(kwargs.get("device") or "").strip()
        fresh = bool(kwargs.get("fresh"))
        ev = getattr(getattr(context, "context", None), "event", None)
        umo = str(getattr(ev, "unified_msg_origin", "") or "") if ev is not None else ""
        try:
            image, summary = await _card_renderer(view, device, fresh, umo)
        except Exception as err:
            return f"生成图片失败：{err}"

        if ev is None or _card_sender is None:
            return "当前会话不支持主动发图，下面是数据摘要：\n" + summary
        try:
            await _card_sender(ev, image)
        except Exception as err:
            return f"图片已渲染但发送失败（{err}）。数据摘要：\n{summary}"
        return "已把图片卡片发到当前会话。\n" + summary


def build_tools():
    return [
        MugshotDevicesTool(),
        MugshotDeviceStatusTool(),
        MugshotUsageTool(),
        MugshotServerHealthTool(),
        MugshotMeasureHeartRateTool(),
        MugshotMeasureBloodPressureTool(),
        MugshotMeasureSpo2Tool(),
        MugshotRefreshDeviceTool(),
        MugshotRefreshAllTool(),
        MugshotDeviceHistoryTool(),
        MugshotSendCardTool(),
    ]
