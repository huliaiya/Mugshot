"""插件配置：默认值 + AstrBotConfig 绑定。

WebUI 表单由插件根目录的 _conf_schema.json 生成，AstrBot 在插件 __init__ 时把
配置对象（AstrBotConfig，字典风格）交给插件。这里只负责「读取 + 缺省兜底」，
不自己落盘，避免与 AstrBot 自身的配置管理冲突。
"""

# 指令组名：所有指令都是 /mugshot <子指令>，帮助文案与按钮提示都从这里取
COMMAND_GROUP = "mugshot"

DEFAULTS = {
    "server_url": "http://127.0.0.1:8080",
    "token": "",
    "command_alias": "",
    "fresh_timeout_ms": 8000,
    "fresh_cooldown_ms": 10000,
    "detail_fresh": False,
    "device_btn_per_row": 5,
    "random_backdrop_image": True,
    "auto_update_check": True,
    "github_repo": "huliaiya/Mugshot",
    "update_branch": "atae",
    "github_mirror": "",
    "allow_git_update": False,
}


class Config:
    """配置读取器：未绑定 AstrBotConfig 时全部回退到 DEFAULTS。"""

    def __init__(self):
        self._conf = None

    def bind(self, conf):
        self._conf = conf

    def get(self, key):
        conf = self._conf
        if conf is not None:
            try:
                if key in conf:
                    return conf[key]
            except Exception:
                pass
        return DEFAULTS.get(key)

    def set(self, key, value):
        """写回 AstrBot 配置对象（Token 自愈时使用）。"""
        conf = self._conf
        if conf is None:
            return False
        try:
            conf[key] = value
            return True
        except Exception:
            return False

    def save(self):
        """请求 AstrBot 落盘配置；对象不支持时静默忽略。"""
        conf = self._conf
        saver = getattr(conf, "save_config", None)
        if callable(saver):
            try:
                saver()
            except Exception:
                pass

    def __getitem__(self, key):
        return self.get(key)


config = Config()
