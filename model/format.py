"""上报数据 -> 模板渲染字段 的映射与格式化。

与云崽版 model/format.js 的字段名、输出文案保持一致（两边共用同一套 HTML 模板字段），
时间戳统一按毫秒处理，文本全部为中文。
"""

import math
import time
from datetime import datetime

from .config import COMMAND_GROUP

# 相对时间的分段：秒 / 分钟 / 小时，超过 1 天按天显示
UNITS = [
    (60, 1, "秒"),
    (3600, 60, "分钟"),
    (86400, 3600, "小时"),
]


def pad(n):
    return f"{int(n):02d}"


def _num(v):
    """把任意值转成有限浮点数，转不了返回 None（对应 JS 的 Number.isFinite 判定）。"""
    if isinstance(v, bool) or v is None:
        return None
    if isinstance(v, (int, float)):
        return float(v) if math.isfinite(v) else None
    if isinstance(v, str):
        try:
            f = float(v.strip())
        except ValueError:
            return None
        return f if math.isfinite(f) else None
    return None


def _round(v):
    """四舍五入（JS Math.round 语义，.5 进位）。"""
    return int(math.floor(float(v) + 0.5))


def _now_ms():
    return int(time.time() * 1000)


def format_time(ms):
    t = _num(ms)
    if not t:
        return "从未上报"
    d = datetime.fromtimestamp(t / 1000)
    return f"{d.year}-{pad(d.month)}-{pad(d.day)} {pad(d.hour)}:{pad(d.minute)}:{pad(d.second)}"


def format_short_time(ms):
    t = _num(ms)
    if not t:
        return "从未"
    d = datetime.fromtimestamp(t / 1000)
    return f"{pad(d.month)}-{pad(d.day)} {pad(d.hour)}:{pad(d.minute)}"


def format_ago(ms):
    t = _num(ms)
    if not t:
        return "无记录"
    diff = max(0.0, (_now_ms() - t) / 1000)
    if diff < 10:
        return "刚刚"
    for limit, div, unit in UNITS:
        if diff < limit:
            return f"{int(diff // div)} {unit}前"
    return f"{int(diff // 86400)} 天前"


def screen_text(screen_on):
    return "亮屏中" if screen_on else "息屏"


def battery_status_text(payload):
    p = payload or {}
    if p.get("battery_status") == "full":
        return "已充满"
    if p.get("charging"):
        source = p.get("charging_source")
        if source == "ac":
            return "充电中（交流电）"
        if source == "usb":
            return "充电中（USB）"
        if source == "wireless":
            return "充电中（无线）"
        return "充电中"
    if p.get("battery_status") == "charging":
        return "充电中"
    return "未充电"


def network_text(p):
    p = p or {}
    kind = p.get("network_type")
    if kind == "wifi":
        return "Wi-Fi"
    if kind == "mobile":
        return f"移动网络（{p['network_detail']}）" if p.get("network_detail") else "移动网络"
    if kind == "none":
        return "无网络"
    return "未知"


def battery_temp_c(payload):
    """电池温度，读不到时返回 None。"""
    t = _num((payload or {}).get("battery_temp_c"))
    return t if t is not None and t > 0 else None


def temp_text(payload):
    t = battery_temp_c(payload)
    return "-" if t is None else f"{t:.1f}°C"


def background_apps(payload):
    """后台应用（含小窗/悬浮窗）：后台列表 + 可见非焦点窗口，按包名去重，最多 5 个。"""
    p = payload or {}
    merged = {}  # pkg -> name
    raw_bg = p.get("background_apps")
    if isinstance(raw_bg, list):
        for item in raw_bg[:5]:
            if isinstance(item, dict):
                name = item.get("app") or item.get("package") or ""
                pkg = item.get("package") or name
                if name:
                    merged[pkg] = name
    raw_fg = p.get("foreground_apps")
    if isinstance(raw_fg, list):
        first = raw_fg[0] if isinstance(raw_fg[0], dict) else {}
        focus = p.get("foreground_package") or (first.get("package") or first.get("app") or "")
        for item in raw_fg[:5]:
            if not isinstance(item, dict):
                continue
            name = item.get("app") or item.get("package") or ""
            pkg = item.get("package") or name
            if name and pkg != focus and name != focus and pkg not in merged:
                merged[pkg] = name
    return list(merged.values())[:5]


def battery_level(payload):
    lvl = (payload or {}).get("battery_level")
    if isinstance(lvl, bool) or not isinstance(lvl, (int, float)):
        return None
    return lvl if lvl >= 0 else None


def battery_class(level):
    if level is None:
        return "unknown"
    if level <= 20:
        return "lo"
    if level <= 50:
        return "mid"
    return "hi"


def data_source_meta(source):
    if source == "live":
        return {"text": "实时数据 LIVE", "cls": "live"}
    if source == "none":
        return {"text": "暂无数据", "cls": "none"}
    return {"text": "缓存数据 CACHE", "cls": "cache"}


def mask_device_id(device_id):
    if not device_id:
        return "-"
    s = str(device_id)
    if len(s) <= 12:
        return s
    return s[:8] + "****" + s[-4:]


def mask_request_id(request_id):
    if not request_id:
        return ""
    s = str(request_id)
    if len(s) <= 10:
        return s
    return s[:6] + "…" + s[-4:]


def foreground_text(payload):
    p = payload or {}
    # 分屏/小窗等多窗口：多个应用同时可见时全部列出（Android 端按焦点排序、最多 3 个）
    raw = p.get("foreground_apps")
    multi = []
    if isinstance(raw, list):
        for item in raw:
            name = (item.get("app") or item.get("package")) if isinstance(item, dict) else None
            if name:
                multi.append(name)
    if len(multi) > 1:
        return " / ".join(multi)
    if p.get("foreground_app"):
        return p["foreground_app"]
    if p.get("foreground_package"):
        return p["foreground_package"]
    # 区分「未授权/息屏拿不到」与「确实无应用」，避免笼统的「未知」
    if p.get("screen_on") is False:
        return "未获取（息屏中）"
    return "未获取（需授权使用情况访问 / 息屏）"


def report_timestamp(d):
    """最近上报时间戳：优先 last_report_at，兼容只存了 last_report 的旧服务端数据。"""
    if not d:
        return 0
    ts = _num(d.get("last_report_at"))
    if ts:
        return ts
    last = d.get("last_report")
    if isinstance(last, dict):
        ts = _num(last.get("timestamp"))
        if ts:
            return ts
    return 0


def device_view(d):
    """设备 -> 列表/详情通用视图字段。"""
    if not d:
        return {}
    model = d.get("model") or d.get("Model") or ""
    report_ts = report_timestamp(d)
    return {
        "device_id": d.get("device_id") or "-",
        "device_id_short": mask_device_id(d.get("device_id")),
        "device_model": model or "未知型号",
        "device_name": d.get("device_name") or "未命名设备",
        "online": bool(d.get("online")),
        "last_heartbeat": format_time(d.get("last_heartbeat")),
        "last_heartbeat_ago": format_ago(d.get("last_heartbeat")),
        "last_report_at": format_time(report_ts),
        "last_report_ago": format_ago(report_ts) if report_ts else "从未上报",
        "last_report_short": format_short_time(report_ts),
        "report_count": d.get("report_count") or 0,
        "fresh_count": d.get("fresh_count") or 0,
        "first_seen": format_time(d.get("first_seen")),
    }


def _normalize_watch_kcal(steps, kcal):
    """手表 kcal 单位兜底：官方协议里卡路里字段是「卡」（8685 步回 129240），
    旧版 App 会原样上报。每步超过 0.5 视为卡，换算成千卡后再展示。"""
    if kcal is None or kcal <= 0:
        return kcal
    if steps is not None and steps > 0:
        return _round(kcal / 1000) if kcal / steps > 0.5 else kcal
    return _round(kcal / 1000) if kcal >= 1000 else kcal


def _non_negative(v):
    n = _num(v)
    return n if n is not None and n >= 0 else None


def watch_view(p):
    """手表 payload -> 卡片字段；未开启/未连接时字段留空，由模板决定是否展示。"""
    w = (p or {}).get("watch")
    if not isinstance(w, dict) or not w:
        return {"watch_on": False, "watch_connected": False, "watch_name": "", "watch_line": ""}
    connected = bool(w.get("connected"))
    battery = _num(w.get("battery"))
    has_battery = battery is not None and battery >= 0
    steps = _non_negative(w.get("steps"))
    kcal_raw = _non_negative(w.get("kcal"))
    kcal = None if kcal_raw is None else _normalize_watch_kcal(steps, kcal_raw)
    dist = _non_negative(w.get("distance_m"))
    hr = _non_negative(w.get("heart_rate"))
    spo2 = _non_negative(w.get("spo2"))
    sleep = _non_negative(w.get("sleep_min"))
    sleep_light = _non_negative(w.get("sleep_light_min"))
    sleep_deep = _non_negative(w.get("sleep_deep_min"))
    sleep_awake = _non_negative(w.get("sleep_awake_min"))
    sleep_span = _watch_sleep_span(w.get("sleep_start"), w.get("sleep_end"))
    bp = str(w.get("blood_pressure") or "").strip()
    heart_text = f"{_fmt_num(hr)} 次/分" if hr else "-"
    sleep_text = _watch_sleep_text(sleep, sleep_span)
    sleep_stage_text = _watch_sleep_stage_text(sleep_light, sleep_deep)
    bp_text = bp or "-"
    spo2_text = f"{_fmt_num(spo2)}%" if spo2 else "-"
    # 摘要行：全部健康项都带中文标签，避免只看到「82% · 5820 步 · 72 bpm」这种缺少语义的拼接
    parts = []
    if has_battery:
        parts.append(f"电量 {_round(battery)}%")
    if steps is not None:
        parts.append(f"步数 {_fmt_num(steps)}")
    if hr:
        parts.append(f"心率 {_fmt_num(hr)}")
    if bp:
        parts.append(f"血压 {bp}")
    if spo2:
        parts.append(f"血氧 {_fmt_num(spo2)}%")
    if sleep:
        parts.append(f"睡眠 {sleep_text}")
    if sleep_light is not None and sleep_deep is not None and sleep:
        parts.append(f"浅 {format_minutes(sleep_light)}/深 {format_minutes(sleep_deep)}")
    if dist is not None:
        parts.append(f"距离 {dist / 1000:.1f} 公里" if dist >= 1000 else f"距离 {_fmt_num(dist)} 米")
    line = " · ".join(parts)
    return {
        "watch_on": True,
        "watch_connected": connected,
        "watch_name": w.get("name") or "HryFine 手表",
        "watch_state_text": "已连接" if connected else "未连接",
        "watch_battery_text": f"{_round(battery)}%" if has_battery else "-",
        "watch_battery_class": battery_class(battery) if has_battery else "unknown",
        "watch_battery_width": min(100, max(4, _round(battery))) if has_battery else 100,
        "watch_steps_text": f"{_fmt_num(steps)} 步" if steps is not None else "-",
        "watch_kcal_text": f"{_fmt_num(kcal)} 千卡" if kcal is not None else "-",
        "watch_distance_text": (f"{dist / 1000:.1f} 公里" if dist >= 1000 else f"{_fmt_num(dist)} 米") if dist is not None else "-",
        "watch_heart_text": heart_text,
        "watch_sleep_text": sleep_text,
        "watch_sleep_stage_text": sleep_stage_text,
        "watch_bp_text": bp_text,
        "watch_spo2_text": spo2_text,
        "watch_firmware_text": " / ".join([x for x in (w.get("firmware"), w.get("project")) if x]) or "-",
        "watch_features_text": w.get("features") or "-",
        "watch_sync_text": format_short_time(w.get("updated_at")) if w.get("updated_at") else "-",
        "watch_line": line or ("已连接" if connected else "未连接"),
    }


def _fmt_num(v):
    """整数值去掉小数点，避免出现「5820.0 步」。"""
    if v is None:
        return "-"
    f = float(v)
    return str(int(f)) if f == int(f) else str(f)


def basic_view(p):
    """上报 payload -> 状态卡字段。"""
    payload = p or {}
    level = battery_level(payload)
    return {
        "has_report": bool(payload),
        "foreground_app": foreground_text(payload),
        "screen": screen_text(payload.get("screen_on")),
        "network": network_text(payload),
        "battery": "?" if level is None else level,
        "battery_text": "无数据（本机读不到电量）" if level is None else f"{level}%",
        "battery_class": battery_class(level),
        "battery_width": 100 if level is None else min(100, max(4, level)),
        "charging": battery_status_text(payload),
        "temp_text": temp_text(payload),
        "background_text": "、".join(background_apps(payload)),
        "foreground_pkg": payload.get("foreground_package") or "",
        "activity_text": payload.get("foreground_activity") or "-",
        "usage_detail_text": _usage_detail_text(payload),
    }


def _usage_detail_text(payload):
    """24 小时使用概况：亮屏时长 / 解锁次数 / 应用打开次数 / 当前应用已用时长。
    旧版 App 不带这些字段时返回空串（详情卡不显示该行）。"""
    parts = []
    screen = _num(payload.get("screen_on_24h_min"))
    if screen and screen > 0:
        parts.append(f"亮屏 {format_minutes(screen)}")
    unlock = _num(payload.get("unlock_count_24h"))
    if unlock and unlock > 0:
        parts.append(f"解锁 {_fmt_num(unlock)} 次")
    launch = _num(payload.get("launch_count_24h"))
    if launch and launch > 0:
        parts.append(f"打开应用 {_fmt_num(launch)} 次")
    since = _num(payload.get("foreground_since_ms"))
    if since and since > 0:
        minutes = max(0, _round((_now_ms() - since) / 60000))
        parts.append(f"当前应用已用 {format_minutes(minutes)}")
    return " · ".join(parts)


def status_view(resp):
    """/status 响应 -> status.html / detail.html 渲染数据。"""
    resp = resp or {}
    d = resp.get("device") or {}
    r = resp.get("report") or d.get("last_report") or None
    meta = data_source_meta(resp.get("data_source"))
    view = {}
    view.update(device_view(d))
    view.update(basic_view((r or {}).get("payload") if isinstance(r, dict) else None))
    view.update(watch_view((r or {}).get("payload") if isinstance(r, dict) else None))
    report_ts = 0
    if isinstance(r, dict):
        report_ts = _num(r.get("timestamp")) or _num(r.get("at")) or 0
    view["report_time"] = format_short_time(report_ts or report_timestamp(d))
    view["source_text"] = meta["text"]
    view["source_class"] = meta["cls"]
    view["request_id"] = mask_request_id(resp.get("request_id"))
    view["note"] = resp.get("note") or ""
    view["note_class"] = "warn" if resp.get("stale") else ""
    view["stale"] = bool(resp.get("stale"))
    # 详情模式：最近上报记录（服务端 recent 为正序，倒序展示最新在前）
    # 服务端 recent 条目是扁平的 {at,app,battery,screen}；旧数据可能带 payload，两种都兼容
    recent_raw = d.get("recent") if isinstance(d.get("recent"), list) else []
    recent = list(reversed(recent_raw[-10:]))
    view["recent"] = []
    for h in recent:
        if not isinstance(h, dict):
            continue
        p = h.get("payload") if isinstance(h.get("payload"), dict) else {}
        screen_on = h.get("screen") if isinstance(h.get("screen"), bool) else p.get("screen_on")
        battery = h.get("battery") if isinstance(h.get("battery"), (int, float)) and not isinstance(h.get("battery"), bool) else p.get("battery_level")
        view["recent"].append({
            "time": format_short_time(h.get("at") or p.get("timestamp")),
            "app": h.get("app") or p.get("foreground_app") or p.get("foreground_package") or "未知应用",
            "screen": screen_text(screen_on) if isinstance(screen_on, bool) else "-",
            "battery": f"{battery}%" if isinstance(battery, (int, float)) and not isinstance(battery, bool) and battery >= 0 else "未知",
        })
    return view


def command_for(name):
    return f"/{COMMAND_GROUP} 查看 {name}"


def all_status_view(d):
    """全部设备状态卡片：每台设备的状态 + 使用情况。"""
    d = d or {}
    last = d.get("last_report") if isinstance(d.get("last_report"), dict) else {}
    p = last.get("payload") or {}
    level = battery_level(p)
    usage_raw = p.get("usage_24h") if isinstance(p.get("usage_24h"), list) else []
    usage_max = 1
    for u in usage_raw:
        minutes = _num(u.get("min")) if isinstance(u, dict) else None
        if minutes:
            usage_max = max(usage_max, minutes)
    view = {}
    view.update(device_view(d))
    view.update(watch_view(p))
    view["appText"] = foreground_text(p)
    view["batteryText"] = "无数据（本机读不到电量）" if level is None else f"{level}%"
    view["battery_class"] = battery_class(level)
    view["battery_width"] = 100 if level is None else min(100, max(4, level))
    view["tempText"] = temp_text(p)
    view["backgroundText"] = "、".join(background_apps(p))
    view["screenText"] = "无数据" if p.get("screen_on") is None else screen_text(p.get("screen_on"))
    view["networkText"] = network_text(p) if p.get("network_type") else "无数据"
    view["chargingText"] = battery_status_text(p) if (p.get("charging") or p.get("battery_status")) else "无数据"
    report_ts = report_timestamp(d)
    view["report_time_text"] = format_ago(report_ts) if report_ts else "从未上报"
    total = sum(_usage_minutes(u) for u in usage_raw)
    view["usage_total"] = format_minutes(total) if usage_raw else ""
    view["usage_count"] = f"，共 {len(usage_raw)} 个应用" if usage_raw else ""
    sorted_usage = sorted(usage_raw, key=lambda u: -_usage_minutes(u))
    view["usage"] = []
    for u in sorted_usage:
        if not isinstance(u, dict):
            continue
        minutes = _usage_minutes(u)
        count = u.get("count")
        view["usage"].append({
            "app": u.get("app") or u.get("pkg") or "未知应用",
            "time": format_minutes(minutes),
            "count_text": f"{count}次" if isinstance(count, (int, float)) and not isinstance(count, bool) and count > 0 else "",
            "width": min(100, max(6, _round((minutes / usage_max) * 100))),
        })
    return view


def _usage_minutes(u):
    if not isinstance(u, dict):
        return 0
    minutes = _num(u.get("min"))
    return max(0.0, minutes) if minutes else 0.0


def usage_total_minutes(d):
    """设备近 24 小时使用总分钟数；没有使用数据按 0 处理。"""
    last = (d or {}).get("last_report")
    if not isinstance(last, dict):
        return 0
    payload = last.get("payload")
    if not isinstance(payload, dict):
        return 0
    usage = payload.get("usage_24h")
    if not isinstance(usage, list):
        return 0
    return sum(_usage_minutes(u) for u in usage)


def sort_devices_by_usage(devices):
    """按近 24 小时使用时长从多到少排序；时长相同时在线优先，再按设备名排序，保证顺序稳定。"""
    items = list(devices or [])
    return sorted(
        items,
        key=lambda d: (
            -usage_total_minutes(d),
            0 if (d or {}).get("online") else 1,
            str((d or {}).get("device_name") or (d or {}).get("device_id") or ""),
        ),
    )


def format_minutes(minutes):
    """分钟数 -> 「x小时y分」/「y分钟」。"""
    m = max(0, _round(_num(minutes) or 0))
    if m < 1:
        return "不足1分钟"
    h = m // 60
    r = m % 60
    if not h:
        return f"{r}分钟"
    return f"{h}小时{r}分" if r else f"{h}小时"


def plugin_footer():
    # 卡片会被转发到群聊，页脚只放品牌名，不暴露服务端地址
    return "Mugshot"


def format_uptime(sec):
    """服务端运行时长（秒）-> 「x 天 y 小时」/「x 小时 y 分钟」/「x 分钟」。"""
    s = _num(sec)
    if s is None or s < 0:
        return "-"
    d = int(s // 86400)
    h = int((s % 86400) // 3600)
    m = int((s % 3600) // 60)
    if d > 0:
        return f"{d} 天 {h} 小时"
    if h > 0:
        return f"{h} 小时 {m} 分钟"
    return f"{m} 分钟"


def list_view(d):
    """设备 -> 列表卡片行数据（含电池/前台应用摘要）。"""
    d = d or {}
    last = d.get("last_report") if isinstance(d.get("last_report"), dict) else {}
    p = last.get("payload") or {}
    level = p.get("battery_level")
    view = {}
    view.update(device_view(d))
    view["batteryText"] = f"{level}%" if isinstance(level, (int, float)) and not isinstance(level, bool) else "无数据"
    view["appText"] = p.get("foreground_app") or p.get("foreground_package") or "无数据"
    return view


def usage_view(d):
    """设备 -> 24 小时使用统计行数据（指令卡片与 LLM 工具共用）。"""
    d = d or {}
    last = d.get("last_report") if isinstance(d.get("last_report"), dict) else {}
    payload = last.get("payload")
    p = payload if isinstance(payload, dict) else {}
    usage = p.get("usage_24h") if isinstance(p.get("usage_24h"), list) else []
    usage_max = 1
    for u in usage:
        if isinstance(u, dict):
            usage_max = max(usage_max, _num(u.get("min")) or 0)
    total = sum(_usage_minutes(u) for u in usage)
    ts = report_timestamp(d)
    apps = []
    for u in usage:
        if not isinstance(u, dict):
            continue
        minutes = _usage_minutes(u)
        count = u.get("count")
        apps.append({
            "app": u.get("app") or u.get("pkg") or "未知应用",
            "time": format_minutes(minutes),
            "count_text": f"{count}次" if isinstance(count, (int, float)) and not isinstance(count, bool) and count > 0 else "",
            "width": min(100, max(6, _round((minutes / usage_max) * 100))),
        })
    return {
        "device_name": d.get("device_name") or d.get("device_id") or "未命名设备",
        "device_model": d.get("model") or "未知型号",
        "online": bool(d.get("online")),
        "report_time_text": format_ago(ts) if ts else "从未上报",
        "has_data": len(usage) > 0,
        "total_text": format_minutes(total),
        "usage_count": f"，共 {len(usage)} 个应用" if usage else "",
        "apps": apps,
    }


def _watch_sleep_span(start, end):
    """入睡-起床文本：服务端存的是 HH:mm，两边格式不对就当没有。"""
    a = str(start or "").strip()
    b = str(end or "").strip()
    if len(a) != 5 or len(b) != 5 or ":" not in a or ":" not in b:
        return ""
    return f"{a}-{b}"


def _watch_sleep_text(total, span):
    """主值：总时长 + 入睡-起床，保持短，避免撑爆 3 列格子"""
    if not total:
        return "-"
    return format_minutes(total) + (f"（{span}）" if span else "")


def _watch_sleep_stage_text(light, deep):
    """副行：浅睡/深睡分段，用小板显示；只有起止时间的包没有分段，返回空串"""
    if light is None or deep is None:
        return ""
    return f"浅睡 {format_minutes(light)} · 深睡 {format_minutes(deep)}"
