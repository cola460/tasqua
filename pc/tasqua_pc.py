#!/usr/bin/env python3
"""Tasqua PC — cast a local video file to a DLNA TV with chosen audio/subtitle track."""

import argparse
import hashlib
import html
import http.server
import json
import os
import random
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import webbrowser
import xml.sax.saxutils as saxutils
from pathlib import Path

try:
    import requests
except ImportError:
    print("Нужен python3-requests: sudo apt install python3-requests")
    sys.exit(1)

APP = "Tasqua PC"
DEFAULT_PORT = 8765
DISCOVERY_PORT = 48765
CACHE_DIR = Path.home() / ".cache" / "tasqua-pc"
CONFIG_DIR = Path.home() / ".config" / "tasqua-pc"
CONFIG_FILE = CONFIG_DIR / "config.json"
DLNA_FLAGS = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
AV_SVC = "urn:schemas-upnp-org:service:AVTransport:1"
RC_SVC = "urn:schemas-upnp-org:service:RenderingControl:1"

UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"


def log(*a):
    print(*a, flush=True)


# ---------------- UPnP / TV ----------------

def ssdp_locations(timeout=2.0):
    msg = (
        "M-SEARCH * HTTP/1.1\r\n"
        "HOST: 239.255.255.250:1900\r\n"
        'MAN: "ssdp:discover"\r\n'
        "MX: 1\r\n"
        "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
    ).encode()
    locations = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        s.settimeout(0.4)
        s.sendto(msg, ("239.255.255.250", 1900))
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                data, addr = s.recvfrom(65535)
            except socket.timeout:
                continue
            text = data.decode("utf-8", "replace")
            m = re.search(r"(?i)LOCATION:\s*(\S+)", text)
            if m and m.group(1) not in locations:
                locations.append(m.group(1))
        s.close()
    except Exception:
        pass
    return locations


def parse_tv(location):
    r = requests.get(location, timeout=3, headers={"User-Agent": UA})
    xml = r.text
    name_m = re.search(r"<friendlyName>([^<]+)", xml)
    name = html.unescape(name_m.group(1).strip()) if name_m else "TV"
    base = location
    re_svc = re.compile(r"<serviceType>([^<]+)</serviceType>.*?<controlURL>([^<]+)</controlURL>", re.S)
    av = rc = None
    for m in re_svc.finditer(xml):
        st = m.group(1)
        cu = urllib.parse.urljoin(base + "/", html.unescape(m.group(2).strip()))
        if "AVTransport" in st and av is None:
            av = cu
        if "RenderingControl" in st and rc is None:
            rc = cu
    if not av:
        return None
    host = urllib.parse.urlparse(location).hostname
    return {"name": name, "ip": host, "location": location, "av": av, "rc": rc or ""}


def discover_tv(timeout=2.0):
    # try saved IP first via description? Multi-room SSDP is needed anyway.
    locs = ssdp_locations(timeout)
    try:
        cfg = json.loads(CONFIG_FILE.read_text()) if CONFIG_FILE.exists() else {}
    except Exception:
        cfg = {}
    if cfg.get("last_location") and cfg["last_location"] not in locs:
        locs.append(cfg["last_location"])
    tvs = []
    seen = set()
    for loc in locs:
        try:
            tv = parse_tv(loc)
            if tv and tv["av"] not in seen:
                seen.add(tv["av"])
                tvs.append(tv)
        except Exception:
            pass
    if not tvs:
        return None
    # prefer Samsung / saved IP
    saved_ip = cfg.get("last_tv_ip")
    tvs.sort(key=lambda t: (0 if t["ip"] == saved_ip else 1, 0 if "samsung" in t["location"].lower() or "smp" in t["location"].lower() else 1))
    tv = tvs[0]
    try:
        CONFIG_DIR.mkdir(parents=True, exist_ok=True)
        cfg["last_tv_ip"] = tv["ip"]
        cfg["last_location"] = tv["location"]
        CONFIG_FILE.write_text(json.dumps(cfg))
    except Exception:
        pass
    return tv


def soap(url, svc, action, body, timeout=10):
    env = (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
        f'<s:Body><u:{action} xmlns:u="{svc}">{body}</u:{action}></s:Body></s:Envelope>'
    )
    r = requests.post(
        url,
        data=env.encode("utf-8"),
        timeout=timeout,
        headers={
            "Content-Type": 'text/xml; charset="utf-8"',
            "SOAPACTION": f'"{svc}#{action}"',
            "User-Agent": UA,
        },
    )
    return r.status_code, r.text


def xml_escape(s):
    return saxutils.escape(str(s))


def didl(uri, title, mime, size, caption_url=None):
    res_attrs = f' protocolInfo="http-get:*:{mime}:{DLNA_FLAGS}"'
    if size and size > 0:
        res_attrs += f' size="{size}"'
    cap = ""
    if caption_url:
        cap = f'<sec:CaptionInfoEx sec:type="srt">{xml_escape(caption_url)}</sec:CaptionInfoEx>'
    return (
        '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
        'xmlns:dc="http://purl.org/dc/elements/1.1/" '
        'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" '
        'xmlns:sec="http://www.sec.co.kr/">'
        '<item id="0" parentID="-1" restricted="1">'
        f'<dc:title>{xml_escape(title)}</dc:title>'
        '<upnp:class>object.item.videoItem.movie</upnp:class>'
        f'<res{res_attrs}>{xml_escape(uri)}</res>{cap}'
        '</item></DIDL-Lite>'
    )


def tv_set_uri(tv, uri, title, mime, size, caption_url=None):
    meta = didl(uri, title, mime, size, caption_url)
    body = (
        "<InstanceID>0</InstanceID>"
        f"<CurrentURI>{xml_escape(uri)}</CurrentURI>"
        f"<CurrentURIMetaData>{xml_escape(meta)}</CurrentURIMetaData>"
    )
    return soap(tv["av"], AV_SVC, "SetAVTransportURI", body)


def tv_play(tv):
    return soap(tv["av"], AV_SVC, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")


def tv_pause(tv):
    return soap(tv["av"], AV_SVC, "Pause", "<InstanceID>0</InstanceID>")


def tv_stop(tv):
    try:
        return soap(tv["av"], AV_SVC, "Stop", "<InstanceID>0</InstanceID>", timeout=5)
    except Exception:
        return 0, ""


def tv_seek(tv, tstr):
    body = f"<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>{xml_escape(tstr)}</Target>"
    return soap(tv["av"], AV_SVC, "Seek", body)


def tv_transport(tv):
    code, text = soap(tv["av"], AV_SVC, "GetTransportInfo", "<InstanceID>0</InstanceID>", timeout=5)
    st = re.search(r"<CurrentTransportState>([^<]*)<", text)
    return st.group(1) if st else "?"


def tv_position(tv):
    code, text = soap(tv["av"], AV_SVC, "GetPositionInfo", "<InstanceID>0</InstanceID>", timeout=5)
    pos = re.search(r"<RelTime>([^<]*)<", text)
    dur = re.search(r"<TrackDuration>([^<]*)<", text)
    return (pos.group(1) if pos else "?"), (dur.group(1) if dur else "?")


def tv_volume(tv):
    if not tv.get("rc"):
        return None, None
    try:
        _, t = soap(tv["rc"], RC_SVC, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>", timeout=5)
        m = re.search(r"<CurrentVolume>(\d+)<", t)
        vol = int(m.group(1)) if m else None
        _, t2 = soap(tv["rc"], RC_SVC, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>", timeout=5)
        mm = re.search(r"<CurrentMute>(\d+)<", t2)
        muted = (mm.group(1) == "1") if mm else None
        return vol, muted
    except Exception:
        return None, None


def tv_set_volume(tv, v):
    v = max(0, min(100, int(v)))
    body = f"<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>{v}</DesiredVolume>"
    code, _ = soap(tv["rc"], RC_SVC, "SetVolume", body)
    if code >= 400:
        raise RuntimeError(f"ТВ не изменил громкость (код {code})")


def tv_set_mute(tv, mute):
    body = f"<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>{1 if mute else 0}</DesiredMute>"
    code, _ = soap(tv["rc"], RC_SVC, "SetMute", body)
    if code >= 400:
        raise RuntimeError(f"ТВ не переключил звук (код {code})")


# ---------------- media probing / ffmpeg ----------------

def run(cmd, **kw):
    return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, **kw)


def probe_media(path):
    r = run(["ffprobe", "-v", "error", "-print_format", "json", "-show_format", "-show_streams", str(path)])
    if r.returncode != 0:
        raise RuntimeError("ffprobe не смог прочитать файл: " + (r.stderr.strip() or r.stdout.strip()))
    data = json.loads(r.stdout)
    streams = data.get("streams", [])
    fmt = data.get("format", {})
    videos, audios, subs = [], [], []
    for s in streams:
        typ = s.get("codec_type")
        disp = s.get("disposition") or {}
        tags = s.get("tags") or {}
        item = {
            "index": s.get("index"),
            "codec": s.get("codec_name", "?"),
            "lang": tags.get("language", ""),
            "title": tags.get("title", ""),
            "default": bool(disp.get("default")),
            "forced": bool(disp.get("forced")),
            "channels": s.get("channels"),
            "profile": s.get("profile", ""),
            "width": s.get("width"),
            "height": s.get("height"),
            "attached_pic": bool(disp.get("attached_pic")),
        }
        if typ == "video" and not item["attached_pic"]:
            videos.append(item)
        elif typ == "audio":
            audios.append(item)
        elif typ == "subtitle":
            subs.append(item)
    if not videos:
        raise RuntimeError("В файле нет видео.")
    duration = 0.0
    try:
        duration = float(fmt.get("duration") or 0)
    except Exception:
        pass
    return {"format": fmt, "videos": videos, "audios": audios, "subs": subs, "duration": duration}


def tramp_label(tr, idx, kind):
    lang = tr.get("lang") or "?"
    title = tr.get("title") or ""
    parts = []
    if title:
        parts.append(title)
    parts.append(lang)
    if kind == "audio":
        parts.append(tr.get("codec", ""))
        if tr.get("channels"):
            parts.append(f"{tr['channels']}ch")
    else:
        parts.append(tr.get("codec", ""))
    if tr.get("default"):
        parts.append("по умолчанию")
    if tr.get("forced"):
        parts.append("forced")
    return f"[{idx + 1}] " + " · ".join(p for p in parts if p)


def choose_index(prompt, count):
    while True:
        try:
            val = input(prompt).strip()
            if not val:
                continue
            n = int(val)
            if 1 <= n <= count:
                return n - 1
        except (ValueError, EOFError, KeyboardInterrupt):
            pass
        print(f"Введите число от 1 до {count}.")


def cache_paths(input_path, audio_idx, sub_idx, burn):
    st = os.stat(input_path)
    key = f"{os.path.abspath(input_path)}|{st.st_size}|{st.st_mtime_ns}|a{audio_idx}|s{sub_idx}|b{1 if burn else 0}"
    h = hashlib.sha1(key.encode()).hexdigest()[:16]
    base = CACHE_DIR / h
    if burn:
        return base.with_suffix(".mkv"), base.with_suffix(".srt")
    return base.with_suffix(".mkv"), base.with_suffix(".srt")


def extract_subtitle(path, sub_idx, out_srt):
    out_srt.parent.mkdir(parents=True, exist_ok=True)
    tmp = out_srt.with_suffix(".part.srt")
    r = run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(path), "-map", f"0:{sub_idx}", "-c:s", "srt", str(tmp)])
    if r.returncode != 0:
        raise RuntimeError("Не удалось извлечь субтитры: " + (r.stderr.strip() or "ошибка ffmpeg"))
    # remove ASS override blocks like {\an8} that some TVs show as text
    txt = tmp.read_text(encoding="utf-8", errors="replace")
    txt = re.sub(r"\{[^}]*\}", "", txt)
    out_srt.write_text(txt, encoding="utf-8")
    try:
        tmp.unlink()
    except Exception:
        pass


def cleanup_cache(keep_path, extra_keep=()):
    try:
        keep = set()
        for k in [keep_path] + list(extra_keep):
            if k:
                try:
                    keep.add(Path(k).resolve())
                except Exception:
                    pass
        files = sorted(CACHE_DIR.glob("*"), key=lambda x: x.stat().st_mtime, reverse=True)
        total = sum(f.stat().st_size for f in files if f.is_file())
        free = shutil.disk_usage(CACHE_DIR).free
        limit = 14 * 1024 ** 3
        min_free = 5 * 1024 ** 3
        for f in reversed(files):
            if total <= limit and free >= min_free:
                break
            if f.resolve() in keep or not f.is_file():
                continue
            try:
                size = f.stat().st_size
                f.unlink()
                total -= size
                free += size
            except Exception:
                pass
    except Exception:
        pass


def build_remux(input_path, media, audio_idx, sub_idx, burn, out_file, srt_file, progress_cb=None, keep_paths=()):
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    video = media["videos"][0]
    sub = media["subs"][sub_idx] if sub_idx is not None else None
    if sub is not None and not srt_file.exists():
        if progress_cb:
            progress_cb(1.0, "Извлекаю субтитры…")
        extract_subtitle(input_path, sub["index"], srt_file)
    if out_file.exists() and out_file.stat().st_size > 1000:
        log(f"Использую готовый кэш: {out_file}")
        if progress_cb:
            progress_cb(100.0, "Файл уже подготовлен")
        return out_file

    cleanup_cache(out_file, keep_paths)
    tmp = out_file.with_suffix(".part.mkv")
    try:
        tmp.unlink()
    except Exception:
        pass
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(input_path),
           "-map", f"0:{video['index']}", "-map", f"0:{media['audios'][audio_idx]['index']}"]
    if sub is not None and not burn:
        cmd += ["-map", f"0:{sub['index']}"]
    if burn and sub is not None:
        vf = f"subtitles={str(srt_file).replace(':', '\\:')}:force_style='FontName=Arial,FontSize=22,Outline=1,Shadow=0,MarginV=20'"
        cmd += ["-vf", vf, "-c:v", "libx264", "-preset", "veryfast", "-crf", "22", "-pix_fmt", "yuv420p", "-c:a", "copy"]
    else:
        cmd += ["-c", "copy"]
    if sub is not None and not burn:
        cmd += ["-disposition:s:0", "0"]
    cmd += ["-map_metadata", "0", "-avoid_negative_ts", "make_zero", "-progress", "pipe:1", "-nostats", str(tmp)]

    log("Готовлю выбранную дорожку…")
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
    duration = media.get("duration") or 0
    last_print = 0.0
    last_cb = 0.0
    try:
        for line in proc.stdout:
            if line.startswith("out_time_us="):
                try:
                    us = int(line.split("=", 1)[1].strip())
                except Exception:
                    continue
                pct = 0.0
                if duration > 0:
                    pct = max(0.0, min(99.0, us / 1_000_000.0 / duration * 100.0))
                now = time.time()
                if progress_cb and now - last_cb > 0.3:
                    progress_cb(pct, "Вжигаю субтитры…" if burn else ("Перекодирую…" if burn else "Собираю выбранную дорожку…"))
                    last_cb = now
                if now - last_print > 0.5:
                    print(f"\r  {pct:5.1f}%", end="", flush=True)
                    last_print = now
        proc.wait()
    except Exception:
        proc.kill()
        raise
    print()
    if proc.returncode != 0:
        err = (proc.stderr.read() or "").strip()
        try:
            tmp.unlink()
        except Exception:
            pass
        raise RuntimeError("ffmpeg не смог собрать файл: " + (err[-500:] if err else f"код {proc.returncode}"))
    os.replace(tmp, out_file)
    if progress_cb:
        progress_cb(100.0, "Файл готов")
    return out_file


def parse_time(t):
    parts = []
    for p in str(t).strip().split(":"):
        try:
            parts.append(int(p))
        except Exception:
            return 0
    if len(parts) == 3:
        return parts[0] * 3600 + parts[1] * 60 + parts[2]
    if len(parts) == 2:
        return parts[0] * 60 + parts[1]
    if len(parts) == 1:
        return parts[0]
    return 0


def format_time(sec):
    sec = max(0, int(sec))
    return f"{sec // 3600}:{(sec % 3600) // 60:02d}:{sec % 60:02d}"


def local_ip_for(tv_ip):
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect((tv_ip, 7676))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass
    try:
        return socket.gethostbyname(socket.gethostname())
    except Exception:
        return "127.0.0.1"


def local_ip_any():
    # Prefer a real LAN IPv4 address; skip VPN/TUN ranges like 198.18.0.0/15 (FlClash/Clash).
    cands = []
    try:
        out = subprocess.check_output(["hostname", "-I"], text=True, stderr=subprocess.DEVNULL)
        cands = [x for x in out.split() if re.match(r"^\d+\.\d+\.\d+\.\d+$", x)]
    except Exception:
        pass
    def score(ip):
        octs = [int(x) for x in ip.split(".")]
        if octs[0] == 198 and octs[1] in (18, 19):
            return -1
        if octs[0] == 10:
            return 5
        if octs[0] == 192 and octs[1] == 168:
            return 5
        if octs[0] == 172 and 16 <= octs[1] <= 31:
            return 5
        if not ip.startswith("127."):
            return 1
        return -1
    good = sorted(((score(ip), ip) for ip in cands), reverse=True)
    for sc, ip in good:
        if sc > 0:
            return ip
    return local_ip_for("127.0.0.1")


def pick_free_port(preferred=DEFAULT_PORT):
    for p in [preferred, 0]:
        try:
            s = socket.socket()
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("0.0.0.0", p))
            port = s.getsockname()[1]
            s.close()
            return port
        except Exception:
            continue
    return preferred


# ---------------- Session / controller ----------------

class Session:
    def __init__(self, tv, file_path, source_path, title, duration, media, audio_idx, sub_idx, token, subs_token, srt_path,
                 input_path, key, pc_ip="", port=0, mime="video/x-matroska"):
        self.tv = tv
        self.file_path = str(file_path)
        self.source_path = str(source_path)
        self.input_path = str(input_path)
        self.title = title
        self.duration = duration
        self.media = media
        self.audio_idx = audio_idx
        self.sub_idx = sub_idx
        self.token = token
        self.subs_token = subs_token
        self.srt_path = srt_path
        self.mime = mime
        self.pc_ip = pc_ip
        self.port = port
        self.key = key
        self.lock = threading.RLock()
        self.state = "STOPPED"
        self.position = "0:00:00"
        self.position_sec = 0
        self.duration_tv = ""
        self.volume = None
        self.muted = False
        self.active = True
        self.started_at = time.time()

    @property
    def video_url(self):
        return f"http://{self.pc_ip}:{self.port}/video_{self.token}.mkv"

    @property
    def sub_url(self):
        if self.sub_idx is None:
            return None
        return f"http://{self.pc_ip}:{self.port}/subs_{self.subs_token}.srt"

    @property
    def remote_url(self):
        return f"http://{self.pc_ip}:{self.port}/remote?key={self.key}"

    def cast(self, seek_to=None):
        with self.lock:
            vol, muted = tv_volume(self.tv)
            if vol is not None:
                self.volume = vol
                self.muted = bool(muted)
            code, text = tv_set_uri(self.tv, self.video_url, self.title, self.mime, os.path.getsize(self.file_path), self.sub_url)
            if code >= 400:
                raise RuntimeError(f"ТВ отклонил видео (код {code}): {text[:200]}")
            code, text = tv_play(self.tv)
            if code >= 400:
                raise RuntimeError(f"ТВ не запустил воспроизведение (код {code})")
            if seek_to:
                deadline = time.time() + 8
                while time.time() < deadline:
                    try:
                        if tv_transport(self.tv) == "PLAYING":
                            break
                    except Exception:
                        pass
                    time.sleep(0.4)
                try:
                    tv_seek(self.tv, seek_to)
                except Exception:
                    pass
            self.state = "PLAYING"
            if seek_to:
                self.position = seek_to
                self.position_sec = parse_time(seek_to)
            self.active = True
            self.started_at = time.time()

    def poll_loop(self):
        last_vol = 0.0
        while self.active:
            try:
                if self.tv:
                    st = tv_transport(self.tv)
                    pos, dur = tv_position(self.tv)
                    vol, muted = None, None
                    now = time.time()
                    if now - last_vol >= 15:
                        last_vol = now
                        vol, muted = tv_volume(self.tv)
                    with self.lock:
                        if not self.active:
                            break
                        if st in ("STOPPED", "NO_MEDIA_PRESENT", "NO_MEDIA") and time.time() - self.started_at < 6:
                            self.state = "TRANSITIONING"
                        else:
                            self.state = st
                        if pos and pos != "?":
                            self.position = pos
                            self.position_sec = parse_time(pos)
                        if dur and dur != "?":
                            self.duration_tv = dur
                            dsec = parse_time(dur)
                            if dsec > 0:
                                self.duration = max(self.duration, dsec)
                        if vol is not None:
                            self.volume = vol
                            self.muted = bool(muted)
            except Exception:
                pass
            time.sleep(2.0)

    def snapshot(self):
        with self.lock:
            audios = [{"index": i + 1, "label": tramp_label(a, i, "audio")} for i, a in enumerate(self.media["audios"])]
            subs = [{"index": 0, "label": "Выключены"}] + [{"index": i + 1, "label": tramp_label(s, i, "subtitle")} for i, s in enumerate(self.media["subs"])]
            return {
                "title": self.title,
                "state": self.state,
                "position": self.position,
                "position_sec": self.position_sec,
                "duration": self.duration,
                "duration_str": format_time(int(self.duration)),
                "volume": self.volume,
                "muted": self.muted,
                "audio_tracks": audios,
                "audio_index": self.audio_idx + 1,
                "subtitle_tracks": subs,
                "subtitle_index": (self.sub_idx + 1) if self.sub_idx is not None else 0,
                "tv_name": self.tv["name"],
                "file": os.path.basename(self.source_path),
                "source_path": self.source_path,
                "remote_url": self.remote_url,
            }

    def command(self, action, value=None):
        with self.lock:
            if action == "pause":
                tv_pause(self.tv)
                self.state = "PAUSED_PLAYBACK"
            elif action in ("resume", "play"):
                tv_play(self.tv)
                self.state = "PLAYING"
            elif action == "toggle_pause":
                if self.state == "PLAYING":
                    tv_pause(self.tv)
                    self.state = "PAUSED_PLAYBACK"
                else:
                    tv_play(self.tv)
                    self.state = "PLAYING"
            elif action == "seek":
                sec = max(0, int(value))
                if self.duration and sec > max(0, int(self.duration) - 2):
                    sec = max(0, int(self.duration) - 2)
                tv_seek(self.tv, format_time(sec))
                self.position_sec = sec
                self.position = format_time(sec)
            elif action == "seek_relative":
                sec = max(0, self.position_sec + int(value))
                if self.duration:
                    sec = min(sec, max(0, int(self.duration) - 2))
                tv_seek(self.tv, format_time(sec))
                self.position_sec = sec
                self.position = format_time(sec)
            elif action == "volume":
                v = max(0, min(100, int(value)))
                tv_set_volume(self.tv, v)
                self.volume = v
            elif action == "mute":
                m = bool(value)
                tv_set_mute(self.tv, m)
                self.muted = m
            elif action == "toggle_mute":
                m = not self.muted
                tv_set_mute(self.tv, m)
                self.muted = m
            elif action == "stop":
                tv_stop(self.tv)
                self.state = "STOPPED"
            else:
                raise ValueError("unknown action")
            return self.snapshot()


class AppController:
    def __init__(self, tv, pc_ip, port, key):
        self.tv = tv
        self.pc_ip = pc_ip
        self.port = port
        self.key = key
        self.lock = threading.RLock()
        self.session = None
        self.preparing = False
        self.progress = 0.0
        self.phase = ""
        self.error = ""
        self.exit_requested = False

    def snapshot(self):
        with self.lock:
            sess = self.session
            prep = self.preparing
            prog = self.progress
            phase = self.phase
            err = self.error
            tv = self.tv
        if sess is not None:
            snap = sess.snapshot()
        else:
            tv_name = tv["name"] if tv else ""
            snap = {
                "title": "", "state": "STOPPED", "position": "0:00:00", "position_sec": 0,
                "duration": 0, "duration_str": "0:00:00", "volume": None, "muted": False,
                "audio_tracks": [], "audio_index": 0,
                "subtitle_tracks": [{"index": 0, "label": "Выключены"}], "subtitle_index": 0,
                "tv_name": tv_name, "file": "", "source_path": "",
                "remote_url": f"http://{self.pc_ip}:{self.port}/remote?key={self.key}",
            }
        snap.update({
            "preparing": prep,
            "progress": round(prog, 1),
            "phase": phase,
            "error": err,
            "has_session": sess is not None,
            "pc_ip": self.pc_ip,
            "port": self.port,
            "root_url": f"http://{self.pc_ip}:{self.port}/",
            "tv_connected": tv is not None,
        })
        return snap

    def command(self, action, value=None):
        if action == "exit":
            with self.lock:
                sess = self.session
                self.exit_requested = True
            if sess is not None:
                try:
                    tv_stop(sess.tv)
                except Exception:
                    pass
                with sess.lock:
                    sess.state = "STOPPED"
            return self.snapshot()
        with self.lock:
            sess = self.session
        if sess is None:
            if action == "stop":
                return self.snapshot()
            raise RuntimeError("Сейчас ничего не воспроизводится")
        sess.command(action, value)
        return self.snapshot()

    def start_async(self, path, audio_idx, sub_idx, burn, start_sec=0):
        with self.lock:
            if self.preparing:
                raise RuntimeError("Уже готовлю другое видео, подождите…")
            self.preparing = True
            self.progress = 0.0
            self.phase = "Проверяю файл…"
            self.error = ""
        threading.Thread(
            target=self._start_job,
            args=(path, audio_idx, sub_idx, burn, start_sec),
            daemon=True,
        ).start()

    def _set_progress(self, pct, phase):
        with self.lock:
            self.progress = float(pct)
            if phase:
                self.phase = phase

    def _start_job(self, path, audio_idx, sub_idx, burn, start_sec):
        try:
            path = os.path.abspath(os.path.expanduser(path))
            if not os.path.isfile(path):
                raise RuntimeError("Файл не найден")
            with self.lock:
                self.progress = 2.0
                self.phase = "Читаю дорожки…"
            media = probe_media(path)
            audio_idx = int(audio_idx)
            if not (0 <= audio_idx < len(media["audios"])):
                raise RuntimeError("Неверная дорожка озвучки")
            if sub_idx is not None and int(sub_idx) < 0:
                sub_idx = None
            if sub_idx is not None:
                sub_idx = int(sub_idx)
                if not (0 <= sub_idx < len(media["subs"])):
                    raise RuntimeError("Неверные субтитры")
            burn = bool(burn and sub_idx is not None)
            out_file, srt_file = cache_paths(path, audio_idx, sub_idx, burn)
            with self.lock:
                self.progress = 4.0
                self.phase = "Готовлю поток…"
                cur_sess = self.session
            keep = []
            if cur_sess is not None:
                keep = [cur_sess.file_path, cur_sess.srt_path]
            build_remux(path, media, audio_idx, sub_idx, burn, out_file, srt_file,
                        progress_cb=lambda p, ph: self._set_progress(4.0 + p * 0.86, ph),
                        keep_paths=keep)

            with self.lock:
                self.progress = 92.0
                self.phase = "Ищу телевизор…"
            tv = discover_tv(2.0)
            if tv is None:
                candidate = self.tv
                if candidate:
                    try:
                        tv_transport(candidate)
                        tv = candidate
                    except Exception:
                        tv = None
            if tv is None:
                raise RuntimeError("Телевизор не найден. Проверьте, что ТВ включён и в той же Wi-Fi сети.")
            new_ip = local_ip_for(tv["ip"])
            with self.lock:
                self.tv = tv
                if new_ip:
                    self.pc_ip = new_ip

            with self.lock:
                old = self.session
                if old is not None:
                    old.active = False
            if old is not None:
                try:
                    tv_stop(tv)
                except Exception:
                    pass

            title = os.path.splitext(os.path.basename(path))[0]
            title = re.sub(r"[._]+", " ", title).strip()
            if not title:
                title = "Видео"
            token = "".join(random.choice("0123456789abcdef") for _ in range(10))
            subs_token = "".join(random.choice("0123456789abcdef") for _ in range(10))
            pc_ip = self.pc_ip
            sess = Session(
                tv, out_file, path, title, media["duration"], media, audio_idx, sub_idx,
                token, subs_token, srt_file, path, self.key, pc_ip=pc_ip, port=self.port
            )
            with self.lock:
                self.progress = 95.0
                self.phase = "Включаю на телевизоре…"
                self.session = sess
            threading.Thread(target=sess.poll_loop, daemon=True).start()
            start_str = format_time(int(start_sec)) if start_sec and int(start_sec) > 0 else None
            try:
                sess.cast(seek_to=start_str)
            except Exception as e:
                raise RuntimeError("Не удалось включить на ТВ: " + str(e))
            with self.lock:
                self.preparing = False
                self.progress = 100.0
                self.phase = ""
                self.error = ""
            log(f"Запущено: {title} ({tv['name']})")
        except Exception as e:
            log("Ошибка запуска:", e)
            with self.lock:
                self.preparing = False
                self.phase = ""
                self.error = str(e)


class InvalidPath(Exception):
    pass


VIDEO_EXTS = {".mkv", ".mp4", ".avi", ".mov", ".m4v", ".ts", ".webm", ".flv", ".wmv", ".mpg", ".mpeg"}


def allowed_roots():
    home = Path.home().resolve()
    roots = [home, Path("/media"), Path("/mnt"), Path("/run/media"), Path("/tmp")]
    return [r.resolve() for r in roots if r.exists()]


def safe_path(p):
    if not p:
        return None
    try:
        rp = Path(os.path.expanduser(str(p))).resolve()
    except Exception:
        return None
    for root in allowed_roots():
        try:
            rp.relative_to(root)
            return rp
        except ValueError:
            continue
    return None


def default_browse_dir():
    home = Path.home()
    for cand in [home / "Downloads" / "Torrent", home / "Downloads", home / "Videos", home]:
        if cand.exists() and cand.is_dir():
            return cand.resolve()
    return home.resolve()


def browse_payload(path_str=None):
    base = safe_path(path_str) if path_str else default_browse_dir()
    if base is None or not base.is_dir():
        base = default_browse_dir()
    dirs = []
    files = []
    try:
        entries = list(base.iterdir())
    except Exception:
        entries = []
    for entry in entries:
        if entry.name.startswith("."):
            continue
        try:
            if entry.is_dir():
                dirs.append({"name": entry.name, "path": str(entry)})
            elif entry.is_file() and entry.suffix.lower() in VIDEO_EXTS:
                st = entry.stat()
                files.append({"name": entry.name, "path": str(entry), "size": st.st_size})
        except Exception:
            pass
    dirs.sort(key=lambda x: x["name"].lower())
    files.sort(key=lambda x: x["name"].lower())
    parent = None
    try:
        par = base.parent.resolve()
        if par != base and safe_path(str(par)) is not None:
            parent = str(par)
    except Exception:
        pass
    shortcuts = []
    home = Path.home()
    for name, p in [("Домашняя", home), ("Загрузки", home / "Downloads"), ("Видео", home / "Videos"),
                    ("Торренты", home / "Downloads" / "Torrent")]:
        try:
            if p.exists() and p.is_dir():
                shortcuts.append({"name": name, "path": str(p.resolve())})
        except Exception:
            pass
    return {"path": str(base), "parent": parent, "dirs": dirs, "files": files, "shortcuts": shortcuts}


def probe_payload(path_str):
    p = safe_path(path_str)
    if p is None or not p.is_file():
        raise RuntimeError("Файл не найден или недоступен")
    media = probe_media(str(p))
    audios = []
    default_audio = 0
    for i, a in enumerate(media["audios"]):
        audios.append({
            "index": i,
            "label": tramp_label(a, i, "audio"),
            "codec": a.get("codec", ""),
            "channels": a.get("channels"),
            "lang": a.get("lang", ""),
            "title": a.get("title", ""),
            "default": bool(a.get("default")),
        })
        if a.get("default") and default_audio == 0:
            default_audio = i
    subs = []
    for i, s in enumerate(media["subs"]):
        subs.append({
            "index": i,
            "label": tramp_label(s, i, "subtitle"),
            "codec": s.get("codec", ""),
            "lang": s.get("lang", ""),
            "title": s.get("title", ""),
            "forced": bool(s.get("forced")),
            "default": bool(s.get("default")),
        })
    v = media["videos"][0]
    return {
        "ok": True,
        "path": str(p),
        "name": p.name,
        "duration": media["duration"],
        "duration_str": format_time(int(media["duration"])),
        "video": {"codec": v.get("codec", ""), "width": v.get("width"), "height": v.get("height")},
        "audios": audios,
        "subs": subs,
        "default_audio": default_audio,
    }


def start_discovery_responder(controller):
    def run_sock():
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", DISCOVERY_PORT))
            sock.settimeout(1.0)
        except Exception:
            sock.close()
            return
        while not controller.exit_requested:
            try:
                data, addr = sock.recvfrom(2048)
                if b"TASQUA_PC_DISCOVER" in data:
                    with controller.lock:
                        sess = controller.session
                        title = sess.title if sess else ""
                    payload = json.dumps({
                        "name": APP,
                        "port": controller.port,
                        "key": controller.key,
                        "title": title,
                    }, ensure_ascii=False).encode("utf-8")
                    sock.sendto(payload, addr)
            except socket.timeout:
                continue
            except Exception:
                time.sleep(0.2)
        try:
            sock.close()
        except Exception:
            pass
    threading.Thread(target=run_sock, daemon=True).start()


# ---------------- Web UI ----------------

REMOTE_HTML = r'''<!doctype html>
<html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<link rel="icon" href="data:image/svg+xml,%3Csvg xmlns=%27http://www.w3.org/2000/svg%27 viewBox=%270 0 32 32%27%3E%3Crect width=%2732%27 height=%2732%27 rx=%278%27 fill=%27%23141b2a%27/%3E%3Cpath d=%27M8 11h16M8 16h16M8 21h10%27 stroke=%27%236ea8ff%27 stroke-width=%273%27 stroke-linecap=%27round%27/%3E%3C/svg%3E">
<title>Tasqua PC</title>
<style>
:root{color-scheme:dark;--bg:#0b0f17;--card:#141b2a;--card2:#1a2233;--border:#263149;--text:#e9eef8;--muted:#93a1bb;--accent:#6ea8ff;--accent2:#ff9d6b;--ok:#5fd08a;--warn:#ffc266;--bad:#ff7f7f}
*{box-sizing:border-box}
body{margin:0;background:radial-gradient(1100px 500px at 80% -10%,#1b2b4a 0,transparent 60%),var(--bg);color:var(--text);font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;min-height:100vh}
.wrap{max-width:1180px;margin:0 auto;padding:18px 16px 36px}
header{display:flex;align-items:center;gap:12px;margin-bottom:16px;flex-wrap:wrap}
.brand{font-size:22px;font-weight:800;letter-spacing:-.02em}.brand span{color:var(--accent2);font-weight:700;margin-left:4px}
.pill{background:#1b2538;border:1px solid var(--border);color:var(--muted);border-radius:999px;padding:5px 10px;font-size:12px}
.spacer{flex:1}
.ghost{background:transparent;border:1px solid var(--border);color:var(--muted);border-radius:10px;padding:7px 11px;font-size:13px;cursor:pointer}
.ghost:hover{color:var(--text);border-color:#3b4b6d}
.grid{display:grid;grid-template-columns:minmax(0,1.05fr) minmax(0,.95fr);gap:14px;align-items:start}
@media(max-width:860px){.grid{grid-template-columns:1fr}}
.card{background:var(--card);border:1px solid var(--border);border-radius:18px;padding:16px;box-shadow:0 16px 40px rgba(0,0,0,.18)}
.card h2{font-size:15px;margin:0 0 12px;font-weight:700;color:var(--text);display:flex;align-items:center;gap:8px}
.card h2 small{font-weight:500;color:var(--muted);font-size:12px}
.status{font-size:13px;font-weight:600;margin-bottom:8px;color:var(--ok)}.status.warn{color:var(--warn)}.status.muted{color:var(--muted)}
.title{font-size:20px;font-weight:750;line-height:1.25;margin:0 0 8px;word-break:break-word}
.sub{font-size:12.5px;color:var(--muted);line-height:1.45;word-break:break-word}
.time{display:flex;justify-content:space-between;font-size:12.5px;color:var(--muted);font-variant-numeric:tabular-nums;margin-top:8px}
input[type=range]{width:100%;accent-color:var(--accent);margin:10px 0 4px;height:26px}
.row{display:flex;gap:8px;flex-wrap:wrap}
button{font:inherit;cursor:pointer}
.btn{flex:1;min-height:46px;border-radius:12px;border:1px solid #30405f;background:var(--card2);color:var(--text);font-weight:650;font-size:14px;padding:0 12px;transition:.15s}
.btn:hover{border-color:#4a5f8c;background:#1f2a40}
.btn.primary{background:var(--accent);border-color:var(--accent);color:#081120}.btn.primary:hover{background:#84b7ff}
.btn.warn{color:var(--warn)}
.btn.danger{color:var(--bad)}
.btn:disabled{opacity:.45;cursor:default}
.iconbtn{flex:0 0 52px;min-height:46px;border-radius:12px;border:1px solid #30405f;background:var(--card2);color:var(--text);font-size:16px;font-weight:650}
.volrow{display:flex;align-items:center;gap:10px;margin-top:12px}.volrow input{flex:1;margin:0}.volval{min-width:30px;text-align:right;color:var(--muted);font-size:13px;font-variant-numeric:tabular-nums}
.empty{text-align:center;color:var(--muted);padding:34px 10px;font-size:14px;line-height:1.5}
.bar{height:8px;border-radius:99px;background:#22304a;overflow:hidden;margin-top:10px}.bar>div{height:100%;background:linear-gradient(90deg,var(--accent),var(--accent2));width:0%;transition:width .3s}
.banner{display:none;margin-bottom:12px;border:1px solid #5c3b3b;background:#2a1a1d;color:#ffb3b3;border-radius:12px;padding:10px 12px;font-size:13px;line-height:1.4}
.banner.show{display:block}
.shortcuts{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:10px}
.chip{border:1px solid var(--border);background:#182134;color:var(--muted);border-radius:999px;padding:6px 10px;font-size:12px}
.chip:hover{color:var(--text);border-color:#40527a}
.pathbox{display:flex;gap:8px;align-items:center;margin-bottom:8px}
.path{flex:1;min-width:0;background:#0f1522;border:1px solid var(--border);border-radius:10px;padding:8px 10px;color:var(--muted);font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;direction:rtl;text-align:left}
.search{width:100%;background:#0f1522;border:1px solid var(--border);border-radius:10px;padding:10px 11px;color:var(--text);font:inherit;font-size:14px;margin-bottom:8px;outline:none}
.search:focus{border-color:var(--accent)}
.list{border:1px solid var(--border);border-radius:12px;overflow:hidden;max-height:420px;overflow-y:auto;background:#101725}
.rowitem{display:flex;gap:10px;align-items:center;width:100%;text-align:left;background:transparent;border:0;border-bottom:1px solid #1e2a40;color:var(--text);padding:11px 12px;font-size:13.5px}
.rowitem:last-child{border-bottom:0}.rowitem:hover{background:#182235}
.rowitem .ico{flex:0 0 22px;color:var(--muted);font-size:15px;text-align:center}
.rowitem .nm{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.rowitem .sz{color:var(--muted);font-size:11.5px;white-space:nowrap}
.backbtn{background:transparent;border:0;color:var(--accent);padding:0;font-size:13px;margin-bottom:8px;cursor:pointer}
.filehead{font-size:14px;font-weight:650;line-height:1.35;margin:0 0 10px;word-break:break-word}
.fieldlabel{font-size:12px;color:var(--muted);text-transform:uppercase;letter-spacing:.06em;margin:14px 0 6px;font-weight:650}
.opt{display:flex;gap:10px;align-items:flex-start;padding:9px 10px;border:1px solid var(--border);border-radius:10px;margin-bottom:6px;cursor:pointer;background:#101725;font-size:13px;line-height:1.35}
.opt input{margin-top:2px;accent-color:var(--accent)}
.opt.sel{border-color:var(--accent);background:#162238}
select{width:100%;background:#0f1522;border:1px solid var(--border);border-radius:10px;padding:10px;color:var(--text);font:inherit;font-size:13.5px}
.check{display:flex;gap:8px;align-items:flex-start;margin-top:10px;font-size:12.5px;color:var(--muted);line-height:1.4}.check input{accent-color:var(--accent);margin-top:2px}
.footer{margin-top:16px;display:flex;gap:10px;flex-wrap:wrap;align-items:center;color:var(--muted);font-size:12px}
.urlbox{background:#101725;border:1px solid var(--border);border-radius:9px;padding:7px 9px;color:var(--text);font-family:ui-monospace,monospace;font-size:12px;word-break:break-all;flex:1;min-width:180px}
.mini{font-size:11.5px;color:var(--muted);margin-top:8px}
.prep{margin-top:10px;padding:10px;border:1px solid var(--border);border-radius:12px;background:#101725;font-size:13px}
.prep .pt{display:flex;justify-content:space-between;gap:10px;color:var(--muted)}.prep .pt b{color:var(--text);font-weight:650}
@media(max-width:520px){.wrap{padding:12px 10px 28px}.card{padding:14px;border-radius:16px}.title{font-size:18px}.btn{min-height:44px}.iconbtn{flex:0 0 48px;min-height:44px}}
</style></head>
<body><div class="wrap">
<header>
  <div class="brand">Tasqua<span>PC</span></div>
  <div class="pill" id="tvpill">телевизор…</div>
  <div class="spacer"></div>
  <button class="ghost" onclick="doExit()">Закрыть</button>
</header>
<div class="banner" id="errbanner"></div>
<div class="grid">
  <section class="card" id="playerCard">
    <h2>Сейчас на телевизоре <small id="stateSmall"></small></h2>
    <div id="playerEmpty" class="empty">Ничего не воспроизводится.<br>Выбери видео в окне справа.</div>
    <div id="playerBody" style="display:none">
      <div class="title" id="title"></div>
      <div class="sub" id="sublabel"></div>
      <div class="status" id="status"></div>
      <div class="time"><span id="pos">0:00:00</span><span id="dur">0:00:00</span></div>
      <input id="seek" type="range" min="0" max="100" value="0" step="1">
      <div class="row">
        <button class="btn" onclick="cmd('seek_relative',-10)">−10 с</button>
        <button class="btn primary" id="pp" onclick="cmd('toggle_pause')">Пауза</button>
        <button class="btn" onclick="cmd('seek_relative',10)">+10 с</button>
      </div>
      <div class="volrow">
        <button class="iconbtn" id="mute" onclick="cmd('toggle_mute')" title="Звук">🔊</button>
        <input id="vol" type="range" min="0" max="100" value="0" step="1">
        <span class="volval" id="volval">--</span>
      </div>
      <div class="row" style="margin-top:10px">
        <button class="btn danger" onclick="cmd('stop')">Остановить показ</button>
      </div>
    </div>
  </section>

  <section class="card" id="libraryCard">
    <h2>Запустить видео <small>файлы на этом компьютере</small></h2>
    <div id="prepBox" class="prep" style="display:none">
      <div class="pt"><b id="prepPhase">Готовлю…</b><span id="prepPct">0%</span></div>
      <div class="bar"><div id="prepBar"></div></div>
    </div>

    <div id="libView">
      <div class="shortcuts" id="shortcuts"></div>
      <div class="pathbox">
        <button class="chip" id="upBtn" onclick="goParent()">↑ Вверх</button>
        <div class="path" id="curpath"></div>
        <button class="chip" onclick="loadDir(currentPath)">Обновить</button>
      </div>
      <input class="search" id="fileFilter" placeholder="Поиск по папке…" oninput="filterList()">
      <div class="list" id="fileList"></div>
      <div class="mini" id="dirInfo"></div>
    </div>

    <div id="setupView" style="display:none">
      <button class="backbtn" onclick="backToLib()">← Выбрать другое видео</button>
      <div class="filehead" id="selFileName"></div>
      <div class="sub" id="selFileMeta"></div>
      <div class="fieldlabel">Озвучка</div>
      <div id="audioOptions"></div>
      <div class="fieldlabel">Субтитры</div>
      <select id="subSelect"></select>
      <label class="check"><input type="checkbox" id="burnSubs"> Вжечь субтитры в картинку (медленно, зато точно покажет любой ТВ)</label>
      <div class="row" style="margin-top:14px">
        <button class="btn primary" id="startBtn" onclick="startPlayback()">Включить на телевизоре</button>
      </div>
      <div class="sub" id="probeError" style="color:var(--bad);margin-top:8px;display:none"></div>
    </div>
  </section>
</div>
<div class="footer">
  <span>С ноутбука или телефона:</span>
  <div class="urlbox" id="rootUrl">—</div>
  <button class="chip" onclick="copyRoot()">Скопировать</button>
</div>
</div>
<script>
const KEY=new URLSearchParams(location.search).get('key')||'';
let state={}, currentPath='', currentParent=null, dirData={shortcuts:[],dirs:[],files:[]}, selected=null, probeData=null;
let seekDrag=false, volDrag=false, wasPreparing=false, pollBusy=false, filterText='';
let libDirTimer=null;
function $(id){return document.getElementById(id);}
function fmt(s){s=Math.max(0,Math.round(Number(s)||0));const h=Math.floor(s/3600),m=Math.floor(s%3600/60),x=s%60;return h+':'+String(m).padStart(2,'0')+':'+String(x).padStart(2,'0');}
function fmtSize(n){if(!n)return '';if(n>=1<<30)return (n/(1<<30)).toFixed(2)+' ГБ';if(n>=1<<20)return Math.round(n/(1<<20))+' МБ';return Math.round(n/1024)+' КБ';}
async function api(path,opts){const sep=path.includes('?')?'&':'?';const r=await fetch(path+sep+'key='+encodeURIComponent(KEY),opts);const txt=await r.text();let data={};try{data=JSON.parse(txt);}catch(e){data={error:txt||('HTTP '+r.status)};}if(!r.ok)throw new Error(data.error||('HTTP '+r.status));return data;}
function showError(msg){const b=$('errbanner');if(msg){b.textContent=msg;b.classList.add('show');}else{b.textContent='';b.classList.remove('show');}}
function render(s){
  state=s;
  $('tvpill').textContent=s.tv_connected?(s.tv_name||'Телевизор'):'телевизор не найден';
  const active=!!s.has_session && s.state && s.state!=='STOPPED' && s.state!=='NO_MEDIA_PRESENT';
  if(s.has_session && s.title){
    $('playerEmpty').style.display='none';$('playerBody').style.display='block';
    $('title').textContent=s.title;
    $('sublabel').textContent=(s.audio_tracks.find(x=>x.index===s.audio_index)||{}).label?('Озвучка: '+s.audio_tracks.find(x=>x.index===s.audio_index).label.replace(/^\[\d+\]\s*/,'')):'';
    if(s.subtitle_index>0){const st=s.subtitle_tracks.find(x=>x.index===s.subtitle_index);if(st)$('sublabel').textContent+=' · Субтитры: '+st.label.replace(/^\[\d+\]\s*/,'');}
    const names={PLAYING:'Идёт показ',PAUSED_PLAYBACK:'Пауза',STOPPED:'Остановлено',TRANSITIONING:'Загрузка…',NO_MEDIA_PRESENT:'Нет медиа'};
    $('status').textContent=names[s.state]||s.state; $('status').className='status '+(s.state==='PLAYING'?'':(s.state==='PAUSED_PLAYBACK'?'warn':'muted'));
    $('stateSmall').textContent=names[s.state]||s.state;
    const dur=Math.max(1,Math.round(s.duration||0));
    if(!seekDrag){$('seek').max=dur;$('seek').value=Math.min(dur,s.position_sec||0);$('pos').textContent=fmt(s.position_sec||0);}
    $('dur').textContent=fmt(s.duration||0);
    $('pp').textContent=s.state==='PLAYING'?'Пауза':'Продолжить';
    if(!volDrag){$('vol').value=s.volume??0;$('volval').textContent=s.volume??'--';}
    $('mute').textContent=s.muted?'🔇':'🔊';
  }else{
    $('playerEmpty').style.display='block';$('playerBody').style.display='none';$('stateSmall').textContent='';
  }
  const prep=!!s.preparing;
  $('prepBox').style.display=prep?'block':'none';
  if(prep){$('prepPhase').textContent=s.phase||'Готовлю…';const p=Math.max(0,Math.min(100,Number(s.progress)||0));$('prepPct').textContent=Math.round(p)+'%';$('prepBar').style.width=p+'%';}
  $('startBtn').disabled=prep;
  if(s.error){showError(s.error);}else if(!probeErrorText){showError('');}
  $('rootUrl').textContent=(s.root_url||'').replace(/\/$/,'')||'—';
  if(wasPreparing && !prep && s.has_session){ backToLib(); loadDir(currentPath||undefined); }
  wasPreparing=prep;
}
let probeErrorText='';
async function poll(){
  if(pollBusy)return; pollBusy=true;
  try{const s=await api('/api/state');render(s);}catch(e){}finally{pollBusy=false;}
}
async function cmd(action,value){
  try{const s=await api('/api/command',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action,value})});render(s);}
  catch(e){showError('Ошибка: '+e.message);}
}
async function doExit(){
  if(!confirm('Остановить показ и закрыть сервер Tasqua PC?'))return;
  try{await api('/api/command',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action:'exit'})});document.body.innerHTML='<div class="wrap"><div class="card"><div class="title">Tasqua PC закрыт</div><div class="sub">Можно закрыть вкладку.</div></div></div>';}catch(e){}
}
function copyRoot(){const t=$('rootUrl').textContent;if(navigator.clipboard)navigator.clipboard.writeText(t).then(()=>{$('rootUrl').textContent='Скопировано: '+t;setTimeout(()=>$('rootUrl').textContent=t,1200);});}
async function loadDir(path){
  try{
    const q=path?('?path='+encodeURIComponent(path)):'';
    const d=await api('/api/browse'+q);
    currentPath=d.path;currentParent=d.parent;dirData=d;
    filterText='';$('fileFilter').value='';
    $('curpath').textContent=d.path;
    const sc=$('shortcuts');sc.innerHTML='';
    (d.shortcuts||[]).forEach(x=>{const b=document.createElement('button');b.className='chip';b.textContent=x.name;b.onclick=()=>loadDir(x.path);sc.appendChild(b);});
    renderList();
  }catch(e){showError('Не удалось открыть папку: '+e.message);}
}
function renderList(){
  const list=$('fileList');list.innerHTML='';
  const f=(filterText||'').toLowerCase();
  const dirs=(dirData.dirs||[]).filter(x=>x.name.toLowerCase().includes(f));
  const files=(dirData.files||[]).filter(x=>x.name.toLowerCase().includes(f));
  dirs.forEach(d=>{
    const b=document.createElement('button');b.className='rowitem';
    b.innerHTML='<span class="ico">▸</span><span class="nm"></span>';
    b.querySelector('.nm').textContent=d.name;
    b.onclick=()=>loadDir(d.path);list.appendChild(b);
  });
  files.forEach(x=>{
    const b=document.createElement('button');b.className='rowitem';
    b.innerHTML='<span class="ico">▶</span><span class="nm"></span><span class="sz"></span>';
    b.querySelector('.nm').textContent=x.name;b.querySelector('.sz').textContent=fmtSize(x.size);
    b.onclick=()=>selectFile(x);list.appendChild(b);
  });
  if(!dirs.length&&!files.length){list.innerHTML='<div class="empty">'+(f?'Ничего не найдено':'В папке нет видеофайлов')+'</div>';}
  $('dirInfo').textContent='Папок: '+dirs.length+' · видео: '+files.length;
}
function filterList(){filterText=$('fileFilter').value.trim();renderList();}
function goParent(){if(currentParent)loadDir(currentParent);}
function backToLib(){selected=null;probeData=null;$('setupView').style.display='none';$('libView').style.display='block';}
async function selectFile(file){
  selected=file;probeErrorText='';$('probeError').style.display='none';
  $('libView').style.display='none';$('setupView').style.display='block';
  $('selFileName').textContent=file.name;$('selFileMeta').textContent='Читаю дорожки…';
  $('audioOptions').innerHTML='';$('subSelect').innerHTML='';
  $('startBtn').disabled=true;
  try{
    const p=await api('/api/probe?path='+encodeURIComponent(file.path));
    probeData=p;
    $('selFileMeta').textContent=fmt(p.duration)+' · '+p.video.width+'×'+p.video.height+' · '+p.video.codec;
    p.audios.forEach((a,i)=>{
      const lab=document.createElement('label');lab.className='opt'+(i===p.default_audio?' sel':'');
      const inp=document.createElement('input');inp.type='radio';inp.name='audio';inp.value=a.index;inp.checked=(i===p.default_audio);
      inp.onchange=()=>{document.querySelectorAll('#audioOptions .opt').forEach(el=>el.classList.remove('sel'));lab.classList.add('sel');};
      const sp=document.createElement('span');sp.textContent=a.label;
      lab.appendChild(inp);lab.appendChild(sp);$('audioOptions').appendChild(lab);
    });
    const sel=$('subSelect');sel.innerHTML='';
    const off=document.createElement('option');off.value='-1';off.textContent='Выключены';sel.appendChild(off);
    p.subs.forEach(s=>{const o=document.createElement('option');o.value=String(s.index);o.textContent=s.label;sel.appendChild(o);});
    sel.value='-1';
    $('burnSubs').checked=false;
    $('burnSubs').parentElement.style.display=p.subs.length?'flex':'none';
    $('startBtn').disabled=false;
  }catch(e){
    probeErrorText=e.message;$('probeError').textContent=e.message;$('probeError').style.display='block';
    $('selFileMeta').textContent='';probeErrorText='';
  }
}
async function startPlayback(){
  if(!selected||!probeData)return;
  const audioEl=document.querySelector('input[name=audio]:checked');
  if(!audioEl)return;
  const audioIdx=Number(audioEl.value);
  const subVal=Number($('subSelect').value);
  const subsIdx=subVal>=0?subVal:-1;
  const burn=$('burnSubs').checked && subsIdx>=0;
  $('startBtn').disabled=true;
  try{
    await api('/api/start',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({file:selected.path,audio:audioIdx,subs:subsIdx,burn_subs:burn})});
    showError('');
    wasPreparing=true;
    await poll();
  }catch(e){showError('Не удалось запустить: '+e.message);$('startBtn').disabled=false;}
}
const seek=$('seek');
seek.addEventListener('pointerdown',()=>{seekDrag=true;});
seek.addEventListener('input',()=>{$('pos').textContent=fmt(seek.value);});
seek.addEventListener('change',async()=>{seekDrag=false;await cmd('seek',Number(seek.value));});
const vol=$('vol');
vol.addEventListener('pointerdown',()=>{volDrag=true;});
vol.addEventListener('input',()=>{$('volval').textContent=vol.value;});
vol.addEventListener('change',async()=>{volDrag=false;await cmd('volume',Number(vol.value));});
loadDir();poll();setInterval(poll,1000);
</script></body></html>'''


class TasquaHTTPServer(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64

    def __init__(self, addr, handler, controller):
        super().__init__(addr, handler)
        self.controller = controller


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        try:
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass

    def log_message(self, fmt, *args):
        pass

    @property
    def controller(self):
        return self.server.controller

    def _send_json(self, obj, code=200):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _send_text(self, text, code=200, ctype="text/plain; charset=utf-8"):
        data = text.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _authorized(self, query):
        key = query.get("key", [""])[0] or self.headers.get("X-Tasqua-Key", "")
        return key == self.controller.key

    def do_HEAD(self):
        u = urllib.parse.urlparse(self.path)
        ctrl = self.controller
        if u.path.startswith("/video_") and u.path.endswith(".mkv"):
            with ctrl.lock:
                sess = ctrl.session
            if sess is not None and u.path == f"/video_{sess.token}.mkv":
                self._serve_video(head=True, sess=sess)
            else:
                self.send_error(404)
            return
        if u.path in ("/", "/remote"):
            query = urllib.parse.parse_qs(u.query)
            key = query.get("key", [""])[0]
            if key != ctrl.key:
                self.send_response(302)
                self.send_header("Location", f"/remote?key={ctrl.key}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            data = REMOTE_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            return
        self.send_error(404)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        query = urllib.parse.parse_qs(u.query)
        ctrl = self.controller
        if u.path.startswith("/video_") and u.path.endswith(".mkv"):
            with ctrl.lock:
                sess = ctrl.session
            if sess is None or u.path != f"/video_{sess.token}.mkv":
                self.send_error(404)
                return
            self._serve_video(head=False, sess=sess)
            return
        if u.path.startswith("/subs_") and u.path.endswith(".srt"):
            with ctrl.lock:
                sess = ctrl.session
            if sess is None or u.path != f"/subs_{sess.subs_token}.srt":
                self.send_error(404)
                return
            try:
                data = Path(sess.srt_path).read_bytes()
            except Exception:
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)
            return
        if u.path in ("/", "/remote"):
            key = query.get("key", [""])[0]
            if key != ctrl.key:
                self.send_response(302)
                self.send_header("Location", f"/remote?key={ctrl.key}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_text(REMOTE_HTML, 200, "text/html; charset=utf-8")
            return
        if u.path == "/api/state":
            if not self._authorized(query):
                self._send_json({"error": "forbidden"}, 403)
                return
            self._send_json(ctrl.snapshot())
            return
        if u.path == "/api/browse":
            if not self._authorized(query):
                self._send_json({"error": "forbidden"}, 403)
                return
            try:
                path = query.get("path", [None])[0]
                self._send_json(browse_payload(path))
            except Exception as e:
                self._send_json({"error": str(e)}, 400)
            return
        if u.path == "/api/probe":
            if not self._authorized(query):
                self._send_json({"error": "forbidden"}, 403)
                return
            try:
                path = query.get("path", [""])[0]
                self._send_json(probe_payload(path))
            except Exception as e:
                self._send_json({"error": str(e)}, 400)
            return
        self.send_error(404)

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        query = urllib.parse.parse_qs(u.query)
        ctrl = self.controller
        if u.path not in ("/api/command", "/api/start"):
            self.send_error(404)
            return
        if not self._authorized(query):
            self._send_json({"error": "forbidden"}, 403)
            return
        try:
            n = int(self.headers.get("Content-Length", "0") or 0)
            body = json.loads(self.rfile.read(n) or b"{}")
        except Exception:
            self._send_json({"error": "bad json"}, 400)
            return
        if u.path == "/api/start":
            try:
                path = body.get("file", "")
                p = safe_path(path)
                if p is None or not p.is_file():
                    raise RuntimeError("Файл не найден или недоступен")
                audio_idx = int(body.get("audio", 0))
                sub_val = int(body.get("subs", -1))
                sub_idx = None if sub_val < 0 else sub_val
                burn = bool(body.get("burn_subs", False))
                start_sec = int(body.get("start_sec", 0) or 0)
                ctrl.start_async(str(p), audio_idx, sub_idx, burn, start_sec)
                self._send_json({"ok": True})
            except Exception as e:
                self._send_json({"error": str(e)}, 409 if "подождите" in str(e) else 400)
            return
        try:
            action = body.get("action", "")
            value = body.get("value")
            snap = ctrl.command(action, value)
            self._send_json(snap)
        except Exception as e:
            self._send_json({"error": str(e)}, 400)

    def _serve_video(self, head=False, sess=None):
        if sess is None:
            return
        path = sess.file_path
        try:
            fsize = os.path.getsize(path)
        except Exception:
            self.send_error(404)
            return
        start, end = 0, fsize - 1
        status = 200
        rng = self.headers.get("Range")
        if rng:
            m = re.match(r"bytes=(\d*)-(\d*)", rng.strip())
            if m:
                if m.group(1):
                    start = int(m.group(1))
                    end = int(m.group(2)) if m.group(2) else fsize - 1
                elif m.group(2):
                    length = int(m.group(2))
                    start = max(0, fsize - length)
                    end = fsize - 1
                end = min(end, fsize - 1)
                if start > end or start >= fsize:
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{fsize}")
                    self.end_headers()
                    return
                status = 206
        length = end - start + 1
        self.send_response(status)
        self.send_header("Content-Type", sess.mime)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{fsize}")
        self.send_header("transferMode.dlna.org", "Streaming")
        self.send_header("contentFeatures.dlna.org", DLNA_FLAGS)
        self.send_header("Connection", "close")
        self.end_headers()
        if head:
            return
        try:
            with open(path, "rb") as f:
                f.seek(start)
                remain = length
                while remain > 0:
                    chunk = f.read(min(256 * 1024, remain))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remain -= len(chunk)
                    self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        self.close_connection = True


# ---------------- CLI / startup ----------------

def zenity_list(title, text, options, selected=0):
    if not (shutil.which("zenity") and os.environ.get("DISPLAY")):
        return None
    cmd = ["zenity", "--list", "--radiolist", f"--title={APP}", f"--text={text}", "--column= ", "--column=Выбор"]
    for i, (val, label) in enumerate(options):
        cmd += ["TRUE" if i == selected else "FALSE", label]
    r = run(cmd)
    if r.returncode != 0:
        return None
    out = r.stdout.strip()
    if not out:
        return None
    if out.startswith("|"):
        out = out.split("|", 1)[1].strip()
    for val, label in options:
        if label == out:
            return val
    return None


def resolve_file_arg(arg):
    p = os.path.expanduser(arg)
    if os.path.isdir(p):
        files = []
        for ext in ("*.mkv", "*.mp4", "*.avi", "*.mov", "*.m4v", "*.ts", "*.webm"):
            files.extend(Path(p).glob(ext))
        files = sorted(files)
        if not files:
            raise RuntimeError("В папке нет видеофайлов.")
        print("Видео в папке:")
        for i, f in enumerate(files, 1):
            print(f"  [{i}] {f.name}")
        if len(files) == 1:
            return str(files[0])
        idx = choose_index("Выберите файл: ", len(files))
        return str(files[idx])
    return p


def pre_discover_tv(controller):
    def bg():
        tv = discover_tv(1.6)
        if tv:
            with controller.lock:
                controller.tv = tv
                ip = local_ip_for(tv["ip"])
                if ip:
                    controller.pc_ip = ip
    threading.Thread(target=bg, daemon=True).start()


def main():
    ap = argparse.ArgumentParser(description="Tasqua PC — веб-пульт и показ локальных видео на DLNA-телевизоре")
    ap.add_argument("file", nargs="?", help="видеофайл (необязательно; можно выбрать в веб-интерфейсе)")
    ap.add_argument("--audio", type=int, default=None, help="номер дорожки озвучки (с 1), только с файлом")
    ap.add_argument("--subs", type=int, default=None, help="номер субтитра (1..N), 0 — выключить, только с файлом")
    ap.add_argument("--burn-subs", action="store_true", help="вжечь субтитры (медленно)")
    ap.add_argument("--no-browser", action="store_true", help="не открывать браузер")
    ap.add_argument("--web", action="store_true", help="открыть веб-пульт без выбора файла в консоли")
    ap.add_argument("--gui", action="store_true", help="то же, что --web")
    ap.add_argument("--start-at", default=None, help="начать с позиции HH:MM:SS")
    ap.add_argument("--port", type=int, default=None, help="порт веб-пульта (по умолчанию 8765)")
    args = ap.parse_args()
    web_only = args.web or args.gui or not args.file

    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        log("Нужны ffmpeg и ffprobe: sudo apt install ffmpeg")
        return 1

    port = pick_free_port(args.port if args.port else DEFAULT_PORT)
    pc_ip = local_ip_any()
    key = "".join(random.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(8))
    controller = AppController(None, pc_ip, port, key)
    server = TasquaHTTPServer(("0.0.0.0", port), Handler, controller)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    start_discovery_responder(controller)
    pre_discover_tv(controller)

    print(f"Tasqua PC запущен. Пульт: http://{pc_ip}:{port}/  (локально: http://127.0.0.1:{port}/)")
    if not web_only:
        try:
            path = resolve_file_arg(args.file)
            if not path or not os.path.isfile(path):
                raise RuntimeError("Файл не выбран.")
            path = os.path.abspath(path)
            media = probe_media(path)
            if not media["audios"]:
                raise RuntimeError("В файле нет звуковых дорожек.")
            default_audio = next((i for i, a in enumerate(media["audios"]) if a.get("default")), 0)
            # CLI flags; otherwise zenity dialog when possible, otherwise defaults
            if args.audio is not None:
                if not (1 <= args.audio <= len(media["audios"])):
                    raise RuntimeError(f"--audio должен быть от 1 до {len(media['audios'])}")
                audio_idx = args.audio - 1
            else:
                chosen = zenity_list("Озвучка", "Выберите дорожку озвучки:",
                                     [(str(i), tramp_label(a, i, "audio")) for i, a in enumerate(media["audios"])], default_audio)
                audio_idx = int(chosen) if chosen is not None else default_audio
            if args.subs is not None:
                if not (0 <= args.subs <= len(media["subs"])):
                    raise RuntimeError(f"--subs должен быть от 0 до {len(media['subs'])}")
                sub_choice = args.subs
            else:
                if media["subs"]:
                    chosen = zenity_list("Субтитры", "Субтитры:",
                                         [("0", "Выключены")] + [(str(i + 1), tramp_label(s, i, "subtitle")) for i, s in enumerate(media["subs"])], 0)
                    sub_choice = int(chosen) if chosen is not None else 0
                else:
                    sub_choice = 0
            sub_idx = None if sub_choice == 0 else sub_choice - 1
            burn = bool(args.burn_subs and sub_idx is not None)
            start_sec = parse_time(args.start_at) if args.start_at else 0
            controller.start_async(path, audio_idx, sub_idx, burn, start_sec)
        except Exception as e:
            log("Ошибка:", e)
            controller.exit_requested = True

    if not args.no_browser and os.environ.get("DISPLAY"):
        threading.Timer(1.0, lambda: webbrowser.open(f"http://127.0.0.1:{port}/")).start()

    def cleanup(sig=None, frame=None):
        controller.exit_requested = True
        with controller.lock:
            sess = controller.session
        if sess is not None:
            try:
                tv_stop(sess.tv)
            except Exception:
                pass
        try:
            server.shutdown()
        except Exception:
            pass
        os._exit(0)

    signal.signal(signal.SIGINT, cleanup)
    signal.signal(signal.SIGTERM, cleanup)
    try:
        while not controller.exit_requested:
            time.sleep(0.3)
    except KeyboardInterrupt:
        cleanup()
    with controller.lock:
        sess = controller.session
    if sess is not None:
        try:
            tv_stop(sess.tv)
        except Exception:
            pass
    server.shutdown()
    log("Готово.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
