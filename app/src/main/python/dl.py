"""Video downloader engine for Network (phone and PC share this file).

run(url, outdir, audio_only) picks the right tool for the link:
    youtube.com / youtu.be      -> pytubefix  (falls back to yt-dlp)
    tiktok.com                  -> yt-dlp
    x.com / twitter.com         -> gallery-dl (falls back to yt-dlp)
    instagram.com               -> instaloader for ONE post by its shortcode (falls back to yt-dlp)
    facebook.com / fb.watch     -> requests + re page reading (falls back to yt-dlp)
It returns a JSON string: {"title": ..., "files": [...], "mux": false}. "mux" is true when the first file is a picture-only MP4
and the second a sound-only M4A that the app has to join (only when can_mux is true). progress() gives "0.42|message" for the app to show.
"""
import json
import os
import re
import sys
import traceback
from urllib.parse import urlparse, unquote, parse_qs

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
      "Chrome/124.0 Safari/537.36")
MEDIA = (".mp4", ".webm", ".mkv", ".mov", ".m4a", ".mp3", ".jpg", ".jpeg", ".png", ".webp", ".gif")

_state = {"p": 0.0, "msg": "", "cancel": False}


class Fail(Exception):
    pass


def progress():
    return "%.3f|%s" % (_state["p"], _state["msg"])


def cancel():
    _state["cancel"] = True


def _set(p=None, msg=None):
    if p is not None:
        _state["p"] = max(0.0, min(1.0, p))
    if msg is not None:
        _state["msg"] = msg
    if _state["cancel"]:
        raise Fail("Cancelled")


def _clean(t):
    t = re.sub(r'[\\/:*?"<>|\r\n\t]+', " ", t or "").strip()
    return (t[:80] or "video")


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
    return None


def _stream_to(url, path, headers=None, total_hint=0, lo=0.0, hi=1.0):
    """Saves a link to a file with requests, reporting progress between lo and hi."""
    import requests
    h = {"User-Agent": UA}
    h.update(headers or {})
    with requests.get(url, headers=h, stream=True, timeout=30) as r:
        if r.status_code not in (200, 206):
            raise Fail("The site refused the download (%d)" % r.status_code)
        total = int(r.headers.get("content-length") or total_hint or 0)
        got = 0
        with open(path, "wb") as f:
            for chunk in r.iter_content(256 * 1024):
                if not chunk:
                    continue
                f.write(chunk)
                got += len(chunk)
                _set(lo + (hi - lo) * (got / total) if total else None)
    return path


# ------------------------------------------------------------------ yt-dlp (TikTok, and the fallback for everything)
def _ytdlp(url, outdir, audio_only=False, extra=None):
    import yt_dlp

    def hook(d):
        if _state["cancel"]:
            raise Fail("Cancelled")
        if d.get("status") == "downloading":
            tot = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            if tot:
                _set(min(0.98, d.get("downloaded_bytes", 0) / tot), "Downloading…")
    opts = {
        "outtmpl": os.path.join(outdir, "%(title).80s.%(ext)s"),
        "noplaylist": True, "quiet": True, "no_warnings": True, "noprogress": True,
        "progress_hooks": [hook], "cachedir": False, "retries": 3, "socket_timeout": 30,
        # one file that already has sound in it: nothing here can join separate picture and sound
        "format": "bestaudio[ext=m4a]/bestaudio/best" if audio_only else "best[ext=mp4][height<=1080]/best[ext=mp4]/best",
    }
    opts.update(extra or {})
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=True)
        if "entries" in info:
            info = next(iter(info["entries"]))
        path = None
        for rd in info.get("requested_downloads") or []:
            path = rd.get("filepath") or path
        path = path or ydl.prepare_filename(info)
    return _clean(info.get("title")), [path]


# ------------------------------------------------------------------ YouTube: pytubefix
def _youtube(url, outdir, audio_only, can_mux=True):
    from pytubefix import YouTube
    _set(0.02, "Looking up the video…")
    state = {"lo": 0.0, "hi": 1.0}

    def on_progress(stream, chunk, remaining):
        tot = stream.filesize or 0
        if tot:
            _set(state["lo"] + (state["hi"] - state["lo"]) * (1 - remaining / tot))
    # the Android VR client hands out direct links and needs no sign-in
    yt = YouTube(url, client="ANDROID_VR", on_progress_callback=on_progress)
    title = _clean(yt.title)
    streams = yt.streams

    def height(s):
        m = re.match(r"(\d+)", s.resolution or "")
        return int(m.group(1)) if m else 0
    if audio_only:
        aud = [s for s in streams.filter(only_audio=True) if (s.mime_type or "").startswith("audio/mp4")]
        if not aud:
            raise Fail("No sound-only stream found")
        best = max(aud, key=lambda s: int((s.abr or "0kbps").replace("kbps", "") or 0))
        _set(msg="Downloading the sound…")
        return title, [best.download(output_path=outdir, filename=title + ".m4a")]
    prog = [s for s in streams.filter(progressive=True, file_extension="mp4")]
    best_prog = max(prog, key=height) if prog else None
    vids = [s for s in streams.filter(adaptive=True, only_video=True, file_extension="mp4")
            if (s.video_codec or "").startswith("avc1") and height(s) <= 1080]
    auds = [s for s in streams.filter(only_audio=True) if (s.mime_type or "").startswith("audio/mp4")]
    best_vid = max(vids, key=height) if vids else None
    if can_mux and best_vid and auds and (not best_prog or height(best_vid) > height(best_prog)):
        best_aud = max(auds, key=lambda s: int((s.abr or "0kbps").replace("kbps", "") or 0))
        state.update(lo=0.0, hi=0.8)
        _set(msg="Downloading the picture…")
        v = best_vid.download(output_path=outdir, filename="video_part.mp4")
        state.update(lo=0.8, hi=0.98)
        _set(msg="Downloading the sound…")
        a = best_aud.download(output_path=outdir, filename="audio_part.m4a")
        return title, [v, a], True
    if best_prog:
        _set(msg="Downloading…")
        return title, [best_prog.download(output_path=outdir, filename=title + ".mp4")]
    raise Fail("No MP4 stream found for this video")


# ------------------------------------------------------------------ X / Twitter: gallery-dl
def _x(url, outdir, audio_only, can_mux=True):
    from gallery_dl import config, job
    _set(0.05, "Reading the post…")
    config.clear()
    config.set((), "base-directory", outdir)
    config.set(("extractor",), "filename", "{tweet_id}_{num}.{extension}")
    config.set(("extractor", "twitter"), "videos", True)
    config.set(("extractor", "twitter"), "retweets", False)
    config.set(("extractor", "twitter"), "replies", False)
    config.set(("extractor", "twitter"), "quoted", False)
    status = job.DownloadJob(url).run()
    files = _found(outdir)
    if not files:
        raise Fail("No media found in that post (it may be private, deleted, or X asks for a login), code %s" % status)
    # a post with a video: keep the videos; a post with only pictures: keep the pictures
    vids = [f for f in files if f.lower().endswith((".mp4", ".webm", ".mov"))]
    keep = vids or files
    m = re.search(r"/status/(\d+)", url)
    return "x_" + (m.group(1) if m else "post"), keep[:1] if vids else keep


def _found(outdir):
    out = []
    for root, _d, names in os.walk(outdir):
        for n in names:
            if n.lower().endswith(MEDIA) and not n.endswith(".part"):
                out.append(os.path.join(root, n))
    return sorted(out, key=lambda p: os.path.getmtime(p))


# ------------------------------------------------------------------ Instagram: instaloader, ONE post by shortcode
def _instagram(url, outdir, audio_only, can_mux=True):
    import instaloader
    path = [p for p in urlparse(url).path.split("/") if p]
    code = None
    for i, p in enumerate(path):
        if p in ("p", "reel", "reels", "tv") and i + 1 < len(path):
            code = path[i + 1]
    if not code:
        raise Fail("That doesn't look like a link to one Instagram post or reel (profile links aren't supported)")
    _set(0.05, "Reading the post…")
    L = instaloader.Instaloader(quiet=True, user_agent=UA, download_pictures=False, download_videos=False,
                                download_video_thumbnails=False, download_geotags=False, download_comments=False,
                                save_metadata=False, compress_json=False, max_connection_attempts=2)
    post = instaloader.Post.from_shortcode(L.context, code)       # exactly one post, never the profile
    items = []
    if post.typename == "GraphSidecar":
        for n in post.get_sidecar_nodes():
            items.append(n.video_url if n.is_video else n.display_url)
    else:
        items.append(post.video_url if post.is_video else post.url)
    items = [u for u in items if u]
    if not items:
        raise Fail("Instagram gave no media for that post")
    vids = [u for u in items if ".mp4" in u.split("?")[0]]
    pick = vids[:1] or items
    files = []
    for n, u in enumerate(pick):
        ext = ".mp4" if u in vids else ".jpg"
        files.append(_stream_to(u, os.path.join(outdir, "instagram_%s_%d%s" % (code, n + 1, ext)),
                                lo=n / len(pick), hi=(n + 1) / len(pick)))
    return "instagram_" + code, files


# ------------------------------------------------------------------ Facebook: requests + re
_FB_PATTERNS = [
    r'hd_src:"([^"]+)"', r'"hd_src":"([^"]+)"', r'"browser_native_hd_url":"([^"]+)"', r'"playable_url_quality_hd":"([^"]+)"',
    r'sd_src:"([^"]+)"', r'"sd_src":"([^"]+)"', r'"browser_native_sd_url":"([^"]+)"', r'"playable_url":"([^"]+)"',
]


def _fb_unescape(s):
    try:
        return json.loads('"' + s + '"')
    except Exception:
        return s.replace("\\/", "/").replace("\\u0025", "%").replace("\\u0026", "&").replace("&amp;", "&")


def _facebook(url, outdir, audio_only, can_mux=True):
    import requests
    _set(0.05, "Reading the page…")
    tries = [url]
    host = (urlparse(url).hostname or "")
    if host.endswith("facebook.com") and not host.startswith(("m.", "mbasic.")):
        tries += [url.replace(host, "m.facebook.com", 1), url.replace(host, "mbasic.facebook.com", 1)]
    link = None
    for u in tries:
        try:
            r = requests.get(u, headers={"User-Agent": UA, "Accept-Language": "en-US,en;q=0.9"}, timeout=25, allow_redirects=True)
        except Exception:
            continue
        html = r.text
        for pat in _FB_PATTERNS:
            m = re.search(pat, html)
            if m:
                link = _fb_unescape(m.group(1))
                break
        if not link:
            m = re.search(r'href="(/video_redirect/\?src=[^"]+)"', html)        # the lightweight mbasic pages
            if m:
                q = parse_qs(urlparse(m.group(1).replace("&amp;", "&")).query)
                if q.get("src"):
                    link = unquote(q["src"][0])
        if link:
            break
    if not link:
        raise Fail("Facebook didn't give out a video link (only public videos work)")
    _set(0.1, "Downloading…")
    path = os.path.join(outdir, "facebook_video.mp4")
    _stream_to(link, path, headers={"Referer": "https://www.facebook.com/"}, lo=0.1, hi=0.98)
    return "facebook_video", [path]


# ------------------------------------------------------------------ entry point
def run(url, outdir, audio_only=False, can_mux=True):
    _state.update(p=0.0, msg="Starting…", cancel=False)
    os.makedirs(outdir, exist_ok=True)
    url = (url or "").strip()
    site = _site(url)
    if site is None:
        return json.dumps({"error": "That site isn't supported. This works with YouTube, TikTok, X, Instagram and Facebook links"})
    primary = {"youtube": _youtube, "x": _x, "instagram": _instagram, "facebook": _facebook}.get(site)
    steps = []
    if primary:
        steps.append((primary.__name__.strip("_"), lambda: primary(url, outdir, audio_only, can_mux)))
    steps.append(("yt-dlp", lambda: _ytdlp(url, outdir, audio_only)))
    errors = []
    for name, fn in steps:
        try:
            res = fn()
            title, files = res[0], res[1]
            mux = len(res) > 2 and res[2]
            files = [f for f in files if f and os.path.exists(f)]
            if not files:
                raise Fail("Nothing was downloaded")
            return json.dumps({"title": title, "files": files, "mux": bool(mux), "via": name})
        except Fail as e:
            if str(e) == "Cancelled":
                return json.dumps({"error": "Cancelled"})
            errors.append("%s: %s" % (name, e))
        except Exception as e:                      # missing library, site change, no network…
            if _state["cancel"]:
                return json.dumps({"error": "Cancelled"})
            errors.append("%s: %s" % (name, str(e).strip().splitlines()[-1][:160] if str(e).strip() else type(e).__name__))
            sys.stderr.write(traceback.format_exc())
        for f in _found(outdir):                     # clear half-finished files before the next try
            try:
                os.remove(f)
            except OSError:
                pass
        _set(0.0, "Trying another way…")
    return json.dumps({"error": " / ".join(errors[-2:])})


if __name__ == "__main__":                          # PC: python dl.py <url> <outdir> [audio]
    import threading

    def _show():
        last = ""
        while not done.is_set():
            cur = progress()
            if cur != last:
                print("PROGRESS " + cur, flush=True)
                last = cur
            done.wait(0.3)
    done = threading.Event()
    threading.Thread(target=_show, daemon=True).start()
    out = run(sys.argv[1], sys.argv[2], "audio" in sys.argv[3:], can_mux=False)      # the PC app has no joiner for separate picture and sound
    done.set()
    print("RESULT " + out, flush=True)
