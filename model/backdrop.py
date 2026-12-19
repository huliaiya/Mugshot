"""渲染背景与强调色：对齐「随机背景图 + 半透明毛玻璃卡片」风格。

- 默认走远程随机图接口（https://t.alcy.cc/mp），在插件侧拉取后内嵌为 data URI：
  渲染时零外网依赖，也不受协议端防盗链影响
- 远程图片会先缩到 720px 宽的 JPEG 再转 base64，避免把几 MB 的原图塞进文转图请求
- 5 分钟内存缓存并自动换图：同一时段的多张卡片共用同一背景，风格统一
- 获取失败回退为随机渐变深色底（纯 CSS，无外网），面板半透明毛玻璃由模板实现
- get_backdrop() 保持同步：插件启动即后台预取，指令到达时缓存通常已就绪
"""

import asyncio
import base64
import io
import random
import time

import aiohttp

from .config import config

BG_API = "https://t.alcy.cc/mp"
CACHE_TTL = 5 * 60  # 秒
RETRY_AFTER_ERROR = 40  # 秒：失败后短退避重试，别让用户等满 5 分钟才有背景图
FETCH_TIMEOUT = 8  # 秒
MAX_WIDTH = 720
JPEG_QUALITY = 60
MAX_INLINE_BYTES = 200 * 1024  # 不转码就内嵌的上限，超过才用 Pillow 压缩

PALETTES = [
    ["#0f2027", "#203a43", "#2c5364"],  # 深蓝青
    ["#1a2a3a", "#2c3e50", "#4ca1af"],  # 蓝
    ["#232526", "#414345", "#4b5e75"],  # 石墨
    ["#0b1b33", "#173a5e", "#2f6f9f"],  # 夜海蓝
    ["#141e30", "#243b55", "#2c7a78"],  # 墨青
    ["#10233d", "#1f4a78", "#3d8fd6"],  # 晴蓝
    ["#0d1b2a", "#1b263b", "#415a77"],  # 深海
    ["#16222a", "#3a6073", "#415a77"],  # 灰蓝
]

_cache = None  # {"data_uri": str, "ts": float}
_refreshing = False
_task = None  # 后台刷新任务


def random_gradient():
    p = random.choice(PALETTES)
    angle = 115 + random.randint(0, 49)  # 115~165 度随机
    return {
        "gradient": f"linear-gradient({angle}deg, {p[0]} 0%, {p[1]} 55%, {p[2]} 100%)",
        "fallbackColor": p[0],
    }


def random_accents():
    """彩色文字色板：固定在蓝色系（不使用紫色），每次渲染随机一个基准色相并小范围旋转出
    6 个高亮度强调色，模板用它给标题（渐变字）、标签、数值着色。"""
    hue = 200 + random.randint(0, 20)  # 200~220：蓝 ~ 青蓝
    offsets = [0, -16, 12, -28, 26, -8]
    # 用老式逗号语法：`hsl(210 88% 70%)` 这种空格语法只有较新的 Chromium 认，
    # 老渲染器会把整条声明判为非法，文字直接退回默认白色（看着就"没颜色"）。
    return [f"hsl({(hue + o + 360) % 360}, 88%, 70%)" for o in offsets]


def _sniff_mime(data):
    """按文件头判断真实图片格式。

    t.alcy.cc 返回的是 webp（不是 jpeg），而旧代码无论拿到什么都标成 image/jpeg：
    Pillow 缺失/不支持 webp 时，data:image/jpeg 里塞的其实是 webp 字节，渲染端解不出
    图片，背景图就悄悄退化成渐变底——这是 AstrBot 侧背景一直是纯色底的主因。
    """
    if data[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    if data[:6] in (b"GIF87a", b"GIF89a"):
        return "image/gif"
    return ""


def _encode(data, ctype):
    """返回 (mime, bytes)：优先保留原始浏览器原生格式，超大才用 Pillow 缩成 JPEG。"""
    sniffed = _sniff_mime(data) or ctype or "image/jpeg"
    if not sniffed.startswith("image/"):
        sniffed = "image/jpeg"
    if len(data) <= MAX_INLINE_BYTES and sniffed in (
        "image/jpeg", "image/png", "image/webp", "image/gif"
    ):
        return sniffed, data
    try:
        from PIL import Image
    except ImportError:
        return sniffed, data
    try:
        img = Image.open(io.BytesIO(data)).convert("RGB")
        if img.width > MAX_WIDTH:
            height = round(img.height * MAX_WIDTH / img.width)
            img = img.resize((MAX_WIDTH, max(1, height)))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=JPEG_QUALITY)
        return "image/jpeg", buf.getvalue()
    except Exception:
        # Pillow 解不了 webp（缺 libwebp）时不要把图丢掉：原样用嗅探到的 mime 内嵌
        return sniffed, data


async def _fetch_backdrop_image():
    api = str(config.get("backdrop_api") or BG_API).strip() or BG_API
    timeout = aiohttp.ClientTimeout(total=FETCH_TIMEOUT)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.get(api) as resp:
            resp.raise_for_status()
            final_url = str(resp.url)
            ctype = (resp.headers.get("content-type") or "image/jpeg").split(";")[0]
            if not ctype.startswith("image/"):
                raise RuntimeError(f"非图片响应（{ctype}）")
            data = await resp.read()
    if len(data) < 1024:
        raise RuntimeError("图片内容过小")
    ctype, data = _encode(data, ctype)
    b64 = base64.b64encode(data).decode("ascii")
    # 公网直链（t.alcy.cc 跳转后的静态图）优先，data URI 垫底：
    # 远程文转图服务能直接拉图就用直链，拉不到/被防盗链挡了还有内嵌图兜底。
    # 用无引号 url()：base64 字符集（A-Za-z0-9+/=）不含可转义字符，Jinja2 转义也能原样通过
    layers = []
    if final_url.startswith(("http://", "https://")):
        layers.append(f"url({final_url}) center / cover no-repeat")
    layers.append(f"url(data:{ctype};base64,{b64}) center / cover no-repeat")
    return ", ".join(layers)


async def _refresh_once(logger):
    global _cache, _refreshing
    if _refreshing or not config.get("random_backdrop_image"):
        return
    _refreshing = True
    try:
        _cache = {"data_uri": await _fetch_backdrop_image(), "ts": time.time()}
        logger.info("[Mugshot] 随机背景图已更新（5 分钟后自动更换）")
    except Exception as err:
        logger.warning(f"[Mugshot] 随机背景图获取失败（{err}），暂用渐变底色，5 分钟后重试")
    finally:
        _refreshing = False


async def _refresh_loop(logger):
    while True:
        await _refresh_once(logger)
        # 成功 5 分钟换一张；失败短退避，避免一直用渐变底
        await asyncio.sleep(CACHE_TTL if _cache else RETRY_AFTER_ERROR)


def start(logger):
    """启动后台预取任务（插件初始化时调用）。"""
    global _task
    if _task is None or _task.done():
        _task = asyncio.create_task(_refresh_loop(logger))


def stop():
    global _task
    if _task is not None and not _task.done():
        _task.cancel()
    _task = None


def get_backdrop():
    """返回背景与彩色文字色板，供模板 {{ backdrop.background }} / {{ backdrop.accents[i] }} 使用；
    背景图未就绪时仅返回渐变底色；色板每次渲染随机。"""
    g = random_gradient()
    accents = random_accents()
    if _cache:
        return {
            "background": f"{_cache['data_uri']}, {g['gradient']}",
            "fallbackColor": g["fallbackColor"],
            "accents": accents,
        }
    return {"background": g["gradient"], "fallbackColor": g["fallbackColor"], "accents": accents}
