"""Video downloader engine for Network. The phone app and the PC app use this same file.

Why it is built this way
------------------------
* yt-dlp goes first for every site, with its own default settings. The older version of this file forced YouTube's "Android VR" client, which
  YouTube now answers with "Sign in to confirm you're not a bot" - that was the sign-in message, not the videos themselves.
* YouTube also wants a small JavaScript puzzle solved for each video. yt-dlp needs a JavaScript engine for that: the PC app gets Deno, and
  the phone app lends it the phone's own browser engine (see set_js_runner).
* Sites change every few weeks and old copies of these tools stop working. So the tools live in a folder of their own and can be renewed
  while the app is installed: by the button in the app, and by themselves when every attempt at a link has failed.

If yt-dlp can't do a link, a tool made for that site is tried: pytubefix (YouTube), instaloader (Instagram), gallery-dl (X, TikTok,
Instagram), and reading the page directly (Facebook).

Commands on the PC:   python dl.py setup <libs>
                      python dl.py get <libs> <url> <outdir> <quality> [browser]
"""
import importlib
import importlib.util
import io
import json
import os
import re
import shutil
import stat
import sys
import threading
import time
import traceback
import types
import zipfile
from urllib.parse import unquote, urlparse

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
      "Chrome/142.0.0.0 Safari/537.36")
MEDIA = (".mp4", ".webm", ".mkv", ".mov", ".m4a", ".mp3", ".opus", ".jpg", ".jpeg", ".png", ".webp", ".gif")
VIDEO = (".mp4", ".webm", ".mkv", ".mov")
RENEW_EVERY = 20 * 3600             # the tools are renewed by themselves at most this often

_state = {}
_js_runner = None
_libs = None


class Fail(Exception):
    """A problem that can be shown to the person as it is."""


def _reset():
    _state.clear()
    _state.update(p=0.0, msg="", cancel=False, title="", thumb="", site="", author="", secs=0)


_reset()


# ------------------------------------------------------------------ what the app calls
def progress():
    """What is happening right now, as JSON."""
    return json.dumps({k: v for k, v in _state.items() if k != "cancel"})


def cancel():
    _state["cancel"] = True


def set_js_runner(fn):
    """fn(code) runs JavaScript and returns what it printed. The phone app passes its browser engine here."""
    global _js_runner
    _js_runner = fn


def use_phone_js():
    from java import jclass                                       # only exists inside the phone app
    box = jclass("com.network.app.JsBox")
    set_js_runner(lambda code: str(box.run(code)))


def _set(p=None, msg=None, **more):
    if p is not None:
        _state["p"] = max(0.0, min(1.0, p))
    if msg is not None:
        _state["msg"] = msg
    _state.update({k: v for k, v in more.items() if v})
    if _state["cancel"]:
        raise Fail("Cancelled")


# ------------------------------------------------------------------ the tools: finding and renewing them
_PURE = ["yt-dlp", "yt-dlp-ejs", "gallery-dl", "instaloader", "pytubefix", "requests", "urllib3", "certifi", "idna", "charset-normalizer"]
# only for the PC: a JavaScript engine, ffmpeg to join picture and sound, and a way to look like a normal browser (TikTok asks for it)
_PC = ["deno", "imageio-ffmpeg", "curl-cffi", "cffi", "pycparser"]
_OPTIONAL = {"curl-cffi", "cffi", "pycparser", "instaloader", "gallery-dl", "pytubefix"}


def _on_android():
    return hasattr(sys, "getandroidapilevel") or "ANDROID_DATA" in os.environ


def _stub_modules():
    """pytubefix imports these two for features that aren't used here (its async side, and running Node). They have no Android version."""
    def gone(*_a, **_k):
        raise RuntimeError("not available here")
    if importlib.util.find_spec("aiohttp") is None:
        m = types.ModuleType("aiohttp")
        m.__getattr__ = lambda name: type(name, (), {"__init__": gone})
        sys.modules["aiohttp"] = m
    if importlib.util.find_spec("nodejs_wheel") is None:
        m, e = types.ModuleType("nodejs_wheel"), types.ModuleType("nodejs_wheel.executable")
        e.ROOT_DIR = ""
        m.executable = e
        for n in ("node", "npm", "npx"):
            setattr(m, n, gone)
            setattr(e, n, gone)
        sys.modules["nodejs_wheel"], sys.modules["nodejs_wheel.executable"] = m, e


def use_libs(libs):
    """Puts the newest downloaded set of tools first in line. Without one, the set packed inside the app is used."""
    global _libs
    _libs = libs
    cur = _current(libs)
    sys.path[:] = [p for p in sys.path if not p.startswith(os.path.join(libs, "set-"))]
    if cur:
        sys.path.insert(0, cur)
    importlib.invalidate_caches()
    return bool(cur)


def _current(libs):
    try:
        with open(os.path.join(libs, "current.txt"), encoding="utf-8") as f:
            p = os.path.join(libs, f.read().strip())
        return p if os.path.isdir(p) else None
    except OSError:
        return None


def _age(libs):
    try:
        return time.time() - os.path.getmtime(os.path.join(libs, "current.txt"))
    except OSError:
        return 1e12


def _http(url):
    import ssl
    import urllib.request
    ctx = ssl.create_default_context()                            # the device's own list of trusted sites…
    try:
        import certifi
        ctx.load_verify_locations(certifi.where())                # …plus the usual one, since some Python installs come without any
    except Exception:
        pass
    req = urllib.request.Request(url, headers={"User-Agent": "NetworkApp/1.0"})
    return urllib.request.urlopen(req, timeout=40, context=ctx)


def _platform_ok(name):
    """Can this wheel (a ready-made package file) run here?"""
    import platform
    py, abi, plat = name[:-4].split("-")[-3:]
    me = "cp%d%d" % sys.version_info[:2]
    if py.startswith("cp"):
        if abi == "abi3":
            if not any(t.startswith("cp3") and t[3:].isdigit() and int(t[3:]) <= sys.version_info[1] for t in py.split(".")):
                return False
        elif me not in py.split(".") or not (abi == me or abi == "none"):
            return False
    elif "py3" not in py:
        return False
    if plat == "any":
        return True
    if _on_android():
        return False
    mach = platform.machine().lower()
    arm = mach in ("arm64", "aarch64")
    if sys.platform.startswith("win"):
        return plat == ("win_arm64" if arm else "win_amd64")
    if sys.platform == "darwin":
        return plat.startswith("macosx") and ("universal2" in plat or plat.endswith("arm64" if arm else "x86_64"))
    return "manylinux" in plat and plat.endswith("aarch64" if arm else "x86_64")


def _python_ok(spec):
    """Reads "Requires-Python" lines such as ">=3.10,!=3.12.0" well enough for these packages."""
    for m in re.finditer(r"(>=|>|<=|<)\s*(\d+)\.(\d+)", spec or ""):
        want, have = (int(m.group(2)), int(m.group(3))), sys.version_info[:2]
        if not {">=": have >= want, ">": have > want, "<=": have <= want, "<": have < want}[m.group(1)]:
            return False
    return True


def _find_wheel(pkg, pin=None):
    """The newest version of a package that runs here: (file name, address, sha256)."""
    with _http("https://pypi.org/pypi/%s/json" % pkg) as r:
        info = json.load(r)

    def pick(files):
        for f in files:
            if (f["packagetype"] == "bdist_wheel" and not f.get("yanked") and _python_ok(f.get("requires_python"))
                    and _platform_ok(f["filename"])):
                return f["filename"], f["url"], f["digests"]["sha256"]

    def key(v):
        return [int(x) for x in re.findall(r"\d+", v)]
    if pin:
        return pick(info["releases"].get(pin, []))
    got = pick(info["urls"])
    if got:
        return got
    for v in sorted((v for v in info["releases"] if re.fullmatch(r"[\d.]+", v)), key=key, reverse=True)[:40]:
        got = pick(info["releases"][v])
        if got:
            return got
    return None


def _fetch_wheel(found, dest):
    import hashlib
    _name, url, sha = found
    with _http(url) as r:
        total = int(r.headers.get("content-length") or 0)
        buf, h = io.BytesIO(), hashlib.sha256()
        while True:
            chunk = r.read(262144)
            if not chunk:
                break
            buf.write(chunk)
            h.update(chunk)
            if total > 4_000_000:
                _state["part"] = buf.tell() / total
            if _state["cancel"]:
                raise Fail("Cancelled")
    if h.hexdigest() != sha:
        raise Fail("A download arrived damaged. Try again")
    with zipfile.ZipFile(buf) as z:
        root = os.path.realpath(dest)
        for i in z.infolist():
            name = i.filename
            m = re.match(r"[^/]+\.data/(scripts|purelib|platlib)/(.+)", name)      # programs inside a package go into bin/
            if m:
                name = ("bin/" if m.group(1) == "scripts" else "") + m.group(2)
            out = os.path.realpath(os.path.join(root, name))
            if not out.startswith(root + os.sep) or i.is_dir():
                continue
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with z.open(i) as a, open(out, "wb") as b:
                shutil.copyfileobj(a, b, 1 << 20)
            if (i.external_attr >> 16) & 0o111 or name.startswith("bin/") or "/binaries/" in name:
                os.chmod(out, os.stat(out).st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def renew(libs, pc=False):
    """Fetches the newest tools from PyPI into a fresh folder and switches to it. The old set stays until the new one is complete."""
    os.makedirs(libs, exist_ok=True)
    old = _current(libs)
    name = "set-%d" % int(time.time() * 1000)
    dest = os.path.join(libs, name)
    os.makedirs(dest)
    todo = _PURE + (_PC if pc else [])
    try:
        ejs = None
        for n, pkg in enumerate(todo):
            _state["part"] = 0
            _set(n / len(todo), "Getting the download tools (%d of %d)…" % (n + 1, len(todo)))
            try:
                found = _find_wheel(pkg, ejs if pkg == "yt-dlp-ejs" else None)
                if not found:
                    raise Fail("%s has no version for this device" % pkg)
                _fetch_wheel(found, dest)
                if pkg == "yt-dlp":            # it names the exact puzzle solver version it works with
                    ejs = _wanted_ejs(dest)
            except Fail as e:
                if str(e) == "Cancelled" or pkg not in _OPTIONAL:
                    raise
            except Exception:
                if pkg not in _OPTIONAL:
                    raise
        with open(os.path.join(libs, "current.tmp"), "w", encoding="utf-8") as f:
            f.write(name)
        os.replace(os.path.join(libs, "current.tmp"), os.path.join(libs, "current.txt"))
    except BaseException:
        shutil.rmtree(dest, ignore_errors=True)
        raise
    finally:
        _state.pop("part", None)
    for d in os.listdir(libs):
        p = os.path.join(libs, d)
        if d.startswith("set-") and p not in (dest, old):
            shutil.rmtree(p, ignore_errors=True)
    _forget_modules()
    use_libs(libs)
    _set(1.0, "The download tools are up to date")


def _wanted_ejs(dest):
    for d in os.listdir(dest):
        if d.startswith("yt_dlp-") and d.endswith(".dist-info"):
            with open(os.path.join(dest, d, "METADATA"), encoding="utf-8") as f:
                m = re.search(r"yt-dlp-ejs==([\d.]+)", f.read())
                return m.group(1) if m else None
    return None


def _forget_modules():
    names = ("yt_dlp", "yt_dlp_ejs", "gallery_dl", "instaloader", "pytubefix", "requests", "urllib3", "certifi", "idna", "charset_normalizer")
    for m in list(sys.modules):
        if m.split(".")[0] in names:
            del sys.modules[m]


def version():
    try:
        return importlib.import_module("yt_dlp.version").__version__
    except Exception:
        return ""


def update(libs):
    """The "Update the download tools" button. Returns JSON."""
    _reset()
    try:
        renew(libs, pc=not _on_android())
        return json.dumps({"ok": True, "version": version()})
    except Fail as e:
        return json.dumps({"error": str(e)})
    except Exception as e:
        return json.dumps({"error": "Couldn't get the tools. Check the internet connection (%s)" % type(e).__name__})


# ------------------------------------------------------------------ helpers
def _clean(t):
    t = re.sub(r'[\\/:*?"<>|\r\n\t\x00-\x1f]+', " ", t or "")
    return re.sub(r"\s+", " ", t).strip(" .")[:80].strip() or "video"


def _site(url):
    host = (urlparse(url).hostname or "").lower()

    def has(*names):
        return any(host == n or host.endswith("." + n) for n in names)
    if has("youtube.com", "youtu.be", "youtube-nocookie.com"):
        return "youtube"
    if has("tiktok.com"):
        return "tiktok"
    if has("x.com", "twitter.com", "t.co"):
        return "x"
    if has("instagram.com", "instagr.am"):
        return "instagram"
    if has("facebook.com", "fb.watch", "fb.com"):
        return "facebook"
    return host[4:] if host.startswith("www.") else host


def _stream_to(url, path, headers=None, lo=0.0, hi=1.0):
    import requests
    h = {"User-Agent": UA}
    h.update(headers or {})
    with requests.get(url, headers=h, stream=True, timeout=30) as r:
        if r.status_code not in (200, 206):
            raise Fail("The site refused the download (%d)" % r.status_code)
        total, got = int(r.headers.get("content-length") or 0), 0
        with open(path, "wb") as f:
            for chunk in r.iter_content(256 * 1024):
                f.write(chunk)
                got += len(chunk)
                _set(lo + (hi - lo) * (got / total) if total else None)
    return path


def _found(outdir):
    out = []
    for root, _d, names in os.walk(outdir):
        out += [os.path.join(root, n) for n in names if n.lower().endswith(MEDIA) and not n.startswith("_thumb")]
    return sorted(out, key=os.path.getmtime)


def _get_thumb(url, outdir):
    """The little picture shown beside the title. Fetched on the side: it must never hold up or break a download."""
    def go():
        try:
            import requests
            r = requests.get(url, headers={"User-Agent": UA}, timeout=15)
            if r.ok and len(r.content) < 6_000_000:
                p = os.path.join(outdir, "_thumb.img")
                with open(p + ".tmp", "wb") as f:
                    f.write(r.content)
                os.replace(p + ".tmp", p)
                _state["thumb"] = p
        except Exception:
            pass
    if url and url.startswith("http"):
        threading.Thread(target=go, daemon=True).start()


def _pc_tools():
    """(ffmpeg, deno) from the tools folder, or from the computer itself."""
    ff = de = None
    cur = _current(_libs) if _libs else None
    if cur:
        b = os.path.join(cur, "imageio_ffmpeg", "binaries")
        if os.path.isdir(b):
            ff = next((os.path.join(b, n) for n in sorted(os.listdir(b)) if n.startswith("ffmpeg")), None)
        b = os.path.join(cur, "bin")
        if os.path.isdir(b):
            de = next((os.path.join(b, n) for n in os.listdir(b) if n in ("deno", "deno.exe")), None)
    return ff or shutil.which("ffmpeg"), de or shutil.which("deno")


# ------------------------------------------------------------------ yt-dlp
def _register_phone_js():
    """Tells yt-dlp about the phone's browser engine, so it can solve YouTube's puzzles without Deno or Node."""
    from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
    from yt_dlp.extractor.youtube.jsc.provider import register_preference, register_provider
    from yt_dlp.globals import plugin_dirs                        # noqa: F401  (only there in versions that have this interface)

    class NetworkPhoneJCP(EJSBaseJCP):
        PROVIDER_VERSION = "1.0"
        BUG_REPORT_LOCATION = "the Network app"
        JS_RUNTIME_NAME = "phone"
        runtime_info = property(lambda self: object())

        def is_available(self):
            return _js_runner is not None and self._available

        def _run_js_runtime(self, stdin):
            _set(msg="Solving the site's check…")
            return str(_js_runner(stdin))
    register_provider(NetworkPhoneJCP)
    register_preference(NetworkPhoneJCP)(lambda _p, _r: 2000)


def _pick(quality, joiner):
    """Chooses what to download. [joiner]: "ffmpeg" (PC) can join anything, "phone" can join an MP4 picture with an M4A sound."""
    limit = {"best": 1080 if joiner == "phone" else 4320}.get(quality) or int(quality)

    def select(ctx):
        # The best size within the limit. Shorts and other upright videos are measured by their narrow side.
        def side(f):
            w, h = f.get("width") or 0, f.get("height") or 0
            return min(w, h) if w and h else h or w

        def kind(f, key):
            return f.get(key) not in (None, "none")

        def plain(f):
            return (f.get("protocol") or "").startswith(("http", "m3u8")) and not f.get("has_drm")

        def rank(f):                                              # within a size: formats every player knows, then direct links, then bitrate
            c = f.get("vcodec") or ""
            return (c.startswith(("avc", "h264")), (f.get("protocol") or "").startswith("http"), f.get("fps") or 0, f.get("tbr") or 0)
        fs = [f for f in ctx["formats"] if plain(f)]
        both = [f for f in fs if (kind(f, "vcodec") and kind(f, "acodec")) or (f.get("vcodec") is None and f.get("ext") in ("mp4", "webm", "mov"))]
        pic = [f for f in fs if kind(f, "vcodec") and f.get("acodec") == "none"]
        snd = [f for f in fs if kind(f, "acodec") and f.get("vcodec") == "none"]
        if joiner == "phone":
            pic = [f for f in pic if f.get("ext") == "mp4" and (f.get("vcodec") or "").startswith(("avc", "h264"))]
            snd = [f for f in snd if f.get("ext") == "m4a" or (f.get("acodec") or "").startswith("mp4a")]
        elif quality != "best":
            snd = [f for f in snd if (f.get("acodec") or "").startswith("mp4a")] or snd

        def best(items):
            ok = [f for f in items if side(f) <= limit * 1.05]
            return max(ok, key=lambda f: (side(f),) + rank(f)) if ok else None
        b, p = best(both), best(pic)
        if not b and not p:                                       # everything is bigger than asked for: take the smallest there is
            b, p = min(both, key=side, default=None), min(pic, key=side, default=None)
        s = max(snd, key=lambda f: (not (f.get("language_preference") or 0) < 0, (f.get("acodec") or "").startswith("mp4a"),
                                    f.get("abr") or f.get("tbr") or 0)) if snd else None
        if p and s and (not b or side(p) > side(b) or (b.get("protocol") or "").startswith("m3u8")):
            if joiner == "phone":
                yield p                                            # two files: the app joins them afterwards
                yield s
            else:
                yield {"format_id": "%s+%s" % (p["format_id"], s["format_id"]), "ext": "mp4", "requested_formats": [p, s],
                       "protocol": "%s+%s" % (p["protocol"], s["protocol"])}
        elif b:
            yield b
        elif p:
            yield p
        else:
            raise Fail("That link has no video that can be saved")
    return select


def _ytdlp(url, outdir, quality, cookies, extra_args=None):
    import yt_dlp
    if _js_runner:
        try:
            _register_phone_js()
        except AssertionError:
            pass                                                  # already registered
        except Exception:
            traceback.print_exc()
    ffmpeg, deno = (None, None) if _on_android() else _pc_tools()
    parts = {}

    def hook(d):
        i = d.get("info_dict") or {}
        if not _state["title"]:
            _state.update(title=i.get("title") or "", author=i.get("uploader") or i.get("channel") or "", secs=int(i.get("duration") or 0))
            _get_thumb(i.get("thumbnail"), outdir)
        if d.get("status") == "downloading":
            tot = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            key = d.get("filename")
            first = parts.setdefault(key, len(parts)) == 0
            done = d.get("downloaded_bytes", 0) / tot if tot else 0
            two = quality != "audio" and i.get("acodec") == "none" or not first
            p = (done * 0.85 if first else 0.85 + done * 0.12) if two else done * 0.97
            sp = d.get("speed")
            _set(p, "Downloading" + (" · %.1f MB/s" % (sp / 1048576) if sp else "…"))
        elif _state["cancel"]:
            raise Fail("Cancelled")

    def after(d):
        if d.get("status") == "started":
            _set(0.97, "Joining picture and sound…")
    opts = {
        "outtmpl": os.path.join(outdir, "%(id).60B.%(format_id).40B.%(ext)s"),
        "noplaylist": True, "playlist_items": "1", "quiet": True, "no_warnings": True, "noprogress": True, "cachedir": False,
        "retries": 5, "fragment_retries": 5, "extractor_retries": 2, "socket_timeout": 30, "concurrent_fragment_downloads": 4,
        "progress_hooks": [hook], "postprocessor_hooks": [after], "merge_output_format": "mp4", "http_chunk_size": 10485760,
        "format": "bestaudio[ext=m4a]/bestaudio/best" if quality == "audio" else _pick(quality, "ffmpeg" if ffmpeg else "phone"),
    }
    if ffmpeg:
        opts["ffmpeg_location"] = ffmpeg
        if quality == "audio":
            opts["postprocessors"] = [{"key": "FFmpegExtractAudio", "preferredcodec": "m4a"}]
    if deno:
        opts["js_runtimes"] = {"deno": {"path": deno}}
    if extra_args:
        opts["extractor_args"] = extra_args
    if cookies.get("browser"):
        opts["cookiesfrombrowser"] = (cookies["browser"],)
    if cookies.get("file"):
        opts["cookiefile"] = cookies["file"]
    _set(0.0, "Looking up the video…")
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=True)
        if info and info.get("entries") is not None:
            info = next(iter([e for e in info["entries"] if e]), None)
        if not info:
            raise Fail("Nothing to download was found at that link")
        files = [rd.get("filepath") for rd in info.get("requested_downloads") or [] if rd.get("filepath")]
    if not files:
        files = _found(outdir)
    # the phone's two parts, picture first
    mux = not ffmpeg and quality != "audio" and len(files) == 2 and files[1].lower().endswith((".m4a", ".mp4"))
    return _clean(info.get("title")), files, mux


# ------------------------------------------------------------------ YouTube, second way: pytubefix
def _pytubefix(url, outdir, quality, cookies):
    _stub_modules()
    from pytubefix import YouTube
    _set(0.0, "Trying another way…")
    joiner = _on_android()
    last = None
    for client in (None, "TV", "MWEB", "WEB_EMBED", "ANDROID_VR", "IOS"):
        try:
            yt = YouTube(url, **({"client": client} if client else {}))
            title, streams = _clean(yt.title), yt.streams
        except Exception as e:
            last = e
            _set()
            continue
        _state.update(title=yt.title)
        _get_thumb(yt.thumbnail_url, outdir)

        def progress_cb(stream, _chunk, left):
            _set(0.97 * (1 - left / (stream.filesize or 1)), "Downloading…")
        yt.register_on_progress_callback(progress_cb)
        if quality == "audio":
            s = streams.filter(only_audio=True, mime_type="audio/mp4").order_by("abr").desc().first() or streams.get_audio_only()
            return title, [s.download(output_path=outdir, filename="sound.m4a")], False
        limit = 1080 if quality == "best" else int(quality)

        def height(x):
            return int(re.sub(r"\D.*", "", x.resolution or "0") or 0)
        prog = max((s for s in streams.filter(progressive=True, file_extension="mp4")), key=height, default=None)
        pic = max((s for s in streams.filter(only_video=True, file_extension="mp4") if (s.video_codec or "").startswith("avc1") and height(s) <= limit),
                  key=height, default=None)
        snd = streams.filter(only_audio=True, mime_type="audio/mp4").order_by("abr").desc().first()
        if joiner and pic and snd and (not prog or height(pic) > height(prog)):
            v = pic.download(output_path=outdir, filename="picture.mp4")
            return title, [v, snd.download(output_path=outdir, filename="sound.m4a")], True
        if prog:
            return title, [prog.download(output_path=outdir, filename="video.mp4")], False
    raise last or Fail("YouTube gave no usable video")


# ------------------------------------------------------------------ X, TikTok and Instagram, second way: gallery-dl
def _gallery(url, outdir, quality, cookies):
    from gallery_dl import config, job
    _set(0.05, "Trying another way…")
    config.clear()
    config.set(("extractor",), "base-directory", outdir)
    config.set(("extractor",), "filename", "{id|tweet_id|shortcode|post_id}_{num:?//}.{extension}")
    config.set(("extractor",), "directory", [])
    config.set(("extractor", "twitter"), "videos", True)
    config.set(("extractor", "twitter"), "quoted", False)
    config.set(("extractor", "instagram"), "videos", True)
    config.set(("extractor", "tiktok"), "videos", True)
    config.set(("output",), "mode", "null")
    if cookies.get("browser"):
        config.set(("extractor",), "cookies", [cookies["browser"]])
    if cookies.get("file"):
        config.set(("extractor",), "cookies", cookies["file"])
    status = job.DownloadJob(url).run()
    files = _found(outdir)
    if not files:
        raise Fail("No media found in that post" if status in (0, None) else "The site asked for a sign-in" if status & 16 else "The post couldn't be read (%s)" % status)
    vids = [f for f in files if f.lower().endswith(VIDEO)]
    return "%s post" % _state["site"], vids[:1] or files, False


# ------------------------------------------------------------------ Instagram, second way: instaloader, one post only
def _instaloader(url, outdir, quality, cookies):
    import instaloader
    m = re.search(r"/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)", urlparse(url).path)
    if not m:
        raise Fail("That isn't a link to one Instagram post or reel")
    _set(0.05, "Trying another way…")
    L = instaloader.Instaloader(quiet=True, download_pictures=False, download_videos=True, download_video_thumbnails=False,
                                download_geotags=False, download_comments=False, save_metadata=False, post_metadata_txt_pattern="",
                                max_connection_attempts=1)
    post = instaloader.Post.from_shortcode(L.context, m.group(1))
    if post.typename == "GraphSidecar":
        items = [(n.video_url, ".mp4") if n.is_video else (n.display_url, ".jpg") for n in post.get_sidecar_nodes()]
    else:
        items = [(post.video_url, ".mp4") if post.is_video else (post.url, ".jpg")]
    items = [i for i in items if i[0]]
    items = [i for i in items if i[1] == ".mp4"][:1] or items
    if not items:
        raise Fail("Instagram gave no media for that post")
    n = len(items)
    files = [_stream_to(u, os.path.join(outdir, "instagram_%s_%d%s" % (m.group(1), k + 1, ext)), lo=k / n, hi=(k + 1) / n)
             for k, (u, ext) in enumerate(items)]
    return _clean((post.caption or "").split("\n")[0] or "instagram %s" % m.group(1)), files, False


# ------------------------------------------------------------------ Facebook, second way: reading the page
_FB = ["browser_native_hd_url", "playable_url_quality_hd", "hd_src", "browser_native_sd_url", "playable_url", "sd_src"]


def _facebook(url, outdir, quality, cookies):
    import requests
    _set(0.05, "Trying another way…")
    host = urlparse(url).hostname or ""
    tries = [url]
    if host.endswith("facebook.com"):
        tries += [url.replace(host, "www.facebook.com", 1), url.replace(host, "m.facebook.com", 1)]
    m = re.search(r"(?:/videos/(?:[^/]+/)?|/reel/|[?&]v=)(\d{6,})", url)
    if m:
        tries.append("https://www.facebook.com/plugins/video.php?href=https%3A%2F%2Fwww.facebook.com%2Fvideo.php%3Fv%3D" + m.group(1))
    for u in dict.fromkeys(tries):
        try:
            html = requests.get(u, headers={"User-Agent": UA, "Accept-Language": "en-US,en;q=0.9", "Sec-Fetch-Mode": "navigate"}, timeout=25).text
        except Exception:
            continue
        for key in _FB:
            hit = re.search(r'"?%s"?\s*:\s*"(https?:[^"]+)"' % key, html)
            if hit:
                try:
                    link = json.loads('"' + hit.group(1) + '"')
                except ValueError:
                    link = hit.group(1).replace("\\/", "/")
                t = re.search(r"<title>([^<]+)</title>", html)
                path = _stream_to(link.replace("&amp;", "&"), os.path.join(outdir, "facebook.mp4"), {"Referer": "https://www.facebook.com/"}, 0.05, 0.98)
                return _clean(t.group(1) if t else "facebook video"), [path], False
        hit = re.search(r'/video_redirect/\?src=([^"&]+)', html)
        if hit:
            return "facebook video", [_stream_to(unquote(hit.group(1)), os.path.join(outdir, "facebook.mp4"), None, 0.05, 0.98)], False
    raise Fail("Facebook didn't give out a video link")


# ------------------------------------------------------------------ putting it together
def _plan(site):
    yt = lambda *a: _ytdlp(*a)                                                        # noqa: E731
    more = {
        # the second round asks YouTube as several other kinds of device
        "youtube": [("yt-dlp (all clients)", lambda *a: _ytdlp(*a, extra_args={"youtube": {"player_client": ["all"]}})), ("pytubefix", _pytubefix)],
        "x": [("gallery-dl", _gallery)],
        "tiktok": [("gallery-dl", _gallery)],
        "instagram": [("instaloader", _instaloader), ("gallery-dl", _gallery)],
        "facebook": [("page", _facebook)],
    }
    return [("yt-dlp", yt)] + more.get(site, [])


_LOGIN = re.compile(r"sign[ -]?in|log[ -]?in|login|authenticat|cookies|not a bot|private|age[- ]restrict|LoginRequired|401 Unauthorized", re.I)
_NET = re.compile(r"getaddrinfo|urlopen error|ProxyError|Unable to connect|Name or service|No address associated|resolve host|Network is unreachable|Temporary failure|Max retries|timed? ?out|ConnectionError|No route to host", re.I)


def _explain(site, errors):
    """One clear sentence for the person, plus what kind of problem it was. The full detail goes along for the "Details" button."""
    text = " ".join(e for _n, e in errors)
    if errors and all(_NET.search(e) for _n, e in errors):
        return "network", "Couldn't reach the site. Check the internet connection"
    if re.search(r"Unsupported URL|isn't a link|not a valid URL", text):
        return "link", "There's no video this can read at that link. Copy the link of the video or post itself"
    if re.search(r"Video unavailable|has been removed|does not exist|404|no longer available", text):
        return "gone", "That video isn't available. It may have been deleted, or isn't shown in your country"
    if re.search(r"private", text, re.I):
        return "login", "That post is private"
    if _LOGIN.search(text):
        return "login", "The site only shows this one to people who are signed in"
    return "other", next((e for _n, e in reversed(errors) if e and len(e) < 140), "Couldn't download that")


def _attempts(url, outdir, quality, cookies, errors):
    for name, fn in _plan(_state["site"]):
        try:
            title, files, mux = fn(url, outdir, quality, cookies)
            files = [f for f in files if f and os.path.exists(f) and os.path.getsize(f) > 0]
            if not files:
                raise Fail("Nothing was downloaded")
            return {"title": title, "files": files, "mux": bool(mux), "via": name, "thumb": _state["thumb"],
                    "author": _state["author"], "secs": _state["secs"], "site": _state["site"]}
        except BaseException as e:
            if _state["cancel"]:
                raise Fail("Cancelled")
            line = re.sub(r"\x1b\[[0-9;]*m", "", str(e)).strip().split("\n")[0]
            errors.append((name, re.sub(r"^ERROR:\s*", "", line)[:220] or type(e).__name__))
            sys.stderr.write(traceback.format_exc())
        for f in _found(outdir):                                  # clear half-finished files before the next try
            try:
                os.remove(f)
            except OSError:
                pass
    return None


def run(url, outdir, quality="1080", libs=None, cookies=None):
    """Downloads one link. quality: "best", "1080", "720", "480" or "audio". Returns JSON:
    {"title", "files", "mux", ...} or {"error", "kind", "detail"}. "mux" means files are a picture and a sound the app has to join."""
    _reset()
    if libs:
        use_libs(libs)
    os.makedirs(outdir, exist_ok=True)
    m = re.search(r"https?://\S+", url or "")                       # share buttons often add text around the link
    if not m:
        return json.dumps({"error": "Paste a link that starts with http", "kind": "link", "detail": ""})
    url = m.group(0)
    cookies = json.loads(cookies) if isinstance(cookies, str) and cookies else cookies or {}
    _state["site"] = _site(url)
    errors = []
    try:
        res = _attempts(url, outdir, quality, cookies, errors)
        kind = _explain(_state["site"], errors)[0] if res is None else ""
        if res is None and libs and kind not in ("network", "link", "gone") and _age(libs) > RENEW_EVERY:
            # Most failures mean a site changed and the tools have caught up since. Renew them once and try again.
            _set(0.0, "Updating the download tools, then trying again…")
            try:
                renew(libs, pc=not _on_android())
            except Fail:
                raise
            except Exception:
                traceback.print_exc()
            else:
                errors.append(("", "— after updating to %s —" % version()))
                res = _attempts(url, outdir, quality, cookies, errors)
        if res:
            return json.dumps(res)
    except Fail as e:
        return json.dumps({"error": str(e), "kind": "cancel" if str(e) == "Cancelled" else "other", "detail": ""})
    kind, text = _explain(_state["site"], errors)
    return json.dumps({"error": text, "kind": kind, "detail": "yt-dlp %s\n" % version() + "\n".join(("%s: %s" % x).lstrip(": ") for x in errors)})


# ------------------------------------------------------------------ the PC app starts this file as a program
def _main():
    done = threading.Event()

    def show():
        last = ""
        while not done.is_set():
            cur = progress()
            if cur != last:
                print("PROGRESS " + cur, flush=True)
                last = cur
            done.wait(0.25)
    # the app says "cancel" on the input, so half-finished files can be cleared away properly
    def listen():
        for line in sys.stdin:
            if line.strip() == "cancel":
                cancel()
    threading.Thread(target=show, daemon=True).start()
    threading.Thread(target=listen, daemon=True).start()
    libs = sys.argv[2]
    if sys.argv[1] == "setup":
        out = update(libs)
    else:
        extra = json.dumps({"browser": sys.argv[6]}) if len(sys.argv) > 6 and sys.argv[6] else None
        out = run(sys.argv[3], sys.argv[4], sys.argv[5], libs, extra)
    done.set()
    print("RESULT " + out, flush=True)
    sys.stdout.flush()
    os._exit(0)


if __name__ == "__main__":
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass
    _main()
