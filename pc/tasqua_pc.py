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


def cleanup_cache(keep_path):
    try:
        files = sorted(CACHE_DIR.glob("*"), key=lambda x: x.stat().st_mtime, reverse=True)
        total = sum(f.stat().st_size for f in files if f.is_file())
        free = shutil.disk_usage(CACHE_DIR).free
        limit = 12 * 1024 ** 3
        min_free = 6 * 1024 ** 3
        for f in reversed(files):
            if total <= limit and free >= min_free:
                break
            if f.resolve() == Path(keep_path).resolve() or not f.is_file():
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


def build_remux(input_path, media, audio_idx, sub_idx, burn, out_file, srt_file):
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    audio = media["audios"][audio_idx]
    video = media["videos"][0]
    sub = media["subs"][sub_idx] if sub_idx is not None else None

    if srt_file.exists() and srt_file.stat().st_size > 0:
        pass
    elif sub is not None:
        extract_subtitle(input_path, sub["index"], srt_file)
    if out_file.exists() and out_file.stat().st_size > 1000:
        log(f"Использую готовый кэш: {out_file}")
        return out_file

    cleanup_cache(out_file)
    tmp = out_file.with_suffix(".part.mkv")
    try:
        tmp.unlink()
    except Exception:
        pass
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(input_path),
           "-map", f"0:{video['index']}", "-map", f"0:{audio['index']}"]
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

    log("Готовлю выбранную дорожку (без перекодирования видео, это быстро)…")
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
    duration = media.get("duration") or 0
    last_print = 0.0
    try:
        for line in proc.stdout:
            if line.startswith("out_time_us="):
                try:
                    us = int(line.split("=", 1)[1].strip())
                except Exception:
                    continue
                if duration > 0 and time.time() - last_print > 0.5:
                    pct = max(0.0, min(99.0, us / 1_000_000.0 / duration * 100.0))
                    print(f"\r  {pct:5.1f}%", end="", flush=True)
                    last_print = time.time()
        proc.wait()
    except KeyboardInterrupt:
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
    return out_file


def start_discovery_responder(session):
    def run_sock():
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", DISCOVERY_PORT))
            sock.settimeout(1.0)
        except Exception:
            sock.close()
            return
        while not session.exit_requested:
            try:
                data, addr = sock.recvfrom(2048)
                if b"TASQUA_PC_DISCOVER" in data:
                    payload = json.dumps({
                        "name": APP,
                        "port": session.port,
                        "key": session.key,
                        "title": session.title,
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


# ---------------- HTTP server + session + web remote ----------------

class Session:
    def __init__(self, tv, file_path, title, duration, media, audio_idx, sub_idx, token, subs_token, srt_path, mime="video/x-matroska", pc_ip="", port=0):
        self.tv = tv
        self.file_path = str(file_path)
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
        self.key = "".join(random.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(8))
        self.lock = threading.RLock()
        self.state = "STOPPED"
        self.position = "0:00:00"
        self.position_sec = 0
        self.duration_tv = ""
        self.volume = None
        self.muted = False
        self.active = True
        self.exit_requested = False
        self.started_at = time.time()
        self.caption_url = None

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
                time.sleep(1.2)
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
        while self.active:
            try:
                if self.active and self.tv:
                    st = tv_transport(self.tv)
                    pos, dur = tv_position(self.tv)
                    with self.lock:
                        self.state = st
                        if pos and pos != "?":
                            self.position = pos
                            self.position_sec = parse_time(pos)
                        if dur and dur != "?":
                            self.duration_tv = dur
                            dsec = parse_time(dur)
                            if dsec > 0:
                                self.duration = max(self.duration, dsec)
                        if int(time.time()) % 5 == 0:
                            vol, muted = tv_volume(self.tv)
                            if vol is not None:
                                self.volume = vol
                                self.muted = bool(muted)
            except Exception:
                pass
            time.sleep(1.2)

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
                "file": os.path.basename(self.file_path),
                "remote_url": self.remote_url,
            }

    def command(self, action, value=None):
        with self.lock:
            if action in ("pause",):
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
                sec = int(value)
                sec = max(0, sec)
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
            elif action == "exit":
                tv_stop(self.tv)
                self.state = "STOPPED"
                self.exit_requested = True
            else:
                raise ValueError("unknown action")
            return self.snapshot()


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


REMOTE_HTML = r"""<!doctype html>
<html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<title>Tasqua PC — пульт</title>
<style>
:root{color-scheme:dark}*{box-sizing:border-box}
body{margin:0;background:#0f1118;color:#e9edf7;font-family:system-ui,-apple-system,Roboto,sans-serif;padding:18px;padding-bottom:32px}
.wrap{max-width:520px;margin:0 auto}
h1{font-size:19px;margin:0 0 4px}.title{font-size:14px;color:#9aa6bf;margin-bottom:16px;line-height:1.35}
.card{background:#181d2b;border:1px solid #283149;border-radius:18px;padding:16px;margin-bottom:14px}
.status{font-size:14px;color:#a7f3d0;margin-bottom:8px}.status.off{color:#fca5a5}
.time{display:flex;justify-content:space-between;font-variant-numeric:tabular-nums;font-size:13px;color:#9aa6bf}
input[type=range]{width:100%;accent-color:#ff8a5c;margin:12px 0}
.row{display:flex;gap:10px;flex-wrap:wrap}
button{flex:1;min-height:48px;border-radius:14px;border:1px solid #33405e;background:#222a3d;color:#e9edf7;font-size:15px;font-weight:600}
button.primary{background:#ff8a5c;border-color:#ff8a5c;color:#1b120c}
button:active{transform:scale(.98)}
.vol{display:flex;align-items:center;gap:10px}.vol input{flex:1}.vol button{flex:0 0 52px}
.volval{min-width:34px;text-align:right;font-variant-numeric:tabular-nums}
.meta{font-size:12px;color:#6f7b94;margin-top:10px;word-break:break-word}
</style></head>
<body><div class="wrap">
<h1>Tasqua PC</h1><div class="title" id="title">Подключение…</div>
<div class="card">
  <div class="status" id="status">—</div>
  <div class="time"><span id="pos">0:00:00</span><span id="dur">0:00:00</span></div>
  <input id="seek" type="range" min="0" max="100" value="0" step="1">
  <div class="row">
    <button onclick="cmd('seek_relative',-10)">−10 с</button>
    <button class="primary" id="pp" onclick="cmd('toggle_pause')">Пауза</button>
    <button onclick="cmd('seek_relative',10)">+10 с</button>
  </div>
</div>
<div class="card">
  <div class="vol">
    <button onclick="cmd('toggle_mute')" id="mute">🔊</button>
    <input id="vol" type="range" min="0" max="100" value="30">
    <span class="volval" id="volval">--</span>
  </div>
  <div class="meta" id="meta"></div>
</div>
<div class="card"><div class="row"><button onclick="cmd('stop')">Стоп</button><button onclick="cmd('exit')">Выход</button></div>
<div class="meta" id="phone"></div></div>
</div>
<script>
const KEY=new URLSearchParams(location.search).get('key')||'';
let dragging=false, volDragging=false, last={};
async function api(path, opts){const sep=path.includes('?')?'&':'?';const r=await fetch(path+sep+'key='+encodeURIComponent(KEY), opts);if(!r.ok)throw new Error(await r.text());return r.json();}
function fmt(s){s=Math.max(0,Math.round(s));const h=Math.floor(s/3600),m=Math.floor(s%3600/60),x=s%60;return h+':'+String(m).padStart(2,'0')+':'+String(x).padStart(2,'0');}
function render(st){
  last=st;
  document.getElementById('title').textContent=st.title||'';
  const statusEl=document.getElementById('status');
  const names={PLAYING:'Идёт воспроизведение',PAUSED_PLAYBACK:'Пауза',STOPPED:'Остановлено',TRANSITIONING:'Загрузка…',NO_MEDIA_PRESENT:'Нет медиа'};
  statusEl.textContent=names[st.state]||st.state;
  statusEl.className='status'+(st.state==='PLAYING'?'':' off');
  if(!dragging){const max=Math.max(1,Math.round(st.duration||0));document.getElementById('seek').max=max;document.getElementById('seek').value=Math.min(max,st.position_sec||0);}
  document.getElementById('pos').textContent=fmt(st.position_sec||0);
  document.getElementById('dur').textContent=fmt(st.duration||0);
  document.getElementById('pp').textContent=st.state==='PLAYING'?'Пауза':'Продолжить';
  if(!volDragging){document.getElementById('vol').value=st.volume??0;document.getElementById('volval').textContent=st.volume??'--';}
  document.getElementById('mute').textContent=st.muted?'🔇':'🔊';
  document.getElementById('meta').textContent='Озвучка: '+((st.audio_tracks.find(x=>x.index===st.audio_index)||{}).label||'—')+' · Субтитры: '+((st.subtitle_tracks.find(x=>x.index===st.subtitle_index)||{}).label||'—')+' · '+st.tv_name;
  const ph=document.getElementById('phone');
  if(ph && st.remote_url){const local=st.remote_url.includes('127.0.0.1')?'':''; ph.textContent='С телефона: '+st.remote_url;}
}
async function poll(){try{render(await api('/api/state'));}catch(e){}}
async function cmd(action,value){try{await api('/api/command',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action,value})});await poll();}catch(e){alert('Ошибка: '+e.message);}}
const seek=document.getElementById('seek');
seek.addEventListener('pointerdown',()=>dragging=true);
seek.addEventListener('input',()=>{document.getElementById('pos').textContent=fmt(seek.value);});
seek.addEventListener('change',async()=>{dragging=false;await cmd('seek',Number(seek.value));});
const vol=document.getElementById('vol');
vol.addEventListener('pointerdown',()=>volDragging=true);
vol.addEventListener('input',()=>{document.getElementById('volval').textContent=vol.value;});
vol.addEventListener('change',async()=>{volDragging=false;await cmd('volume',Number(vol.value));});
poll();setInterval(poll,1000);
</script></body></html>"""


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    session = None

    def log_message(self, fmt, *args):
        pass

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
        self.end_headers()
        self.wfile.write(data)

    def _authorized(self, query):
        key = query.get("key", [""])[0] or self.headers.get("X-Tasqua-Key", "")
        return key == self.session.key

    def do_HEAD(self):
        self._serve_video(head=True)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        query = urllib.parse.parse_qs(u.query)
        if u.path.startswith("/video_") and u.path.endswith(".mkv"):
            if u.path != f"/video_{self.session.token}.mkv":
                self.send_error(404)
                return
            self._serve_video(head=False)
            return
        if u.path == f"/subs_{self.session.subs_token}.srt":
            try:
                data = Path(self.session.srt_path).read_bytes()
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
            if key != self.session.key:
                self.send_response(302)
                self.send_header("Location", f"/remote?key={self.session.key}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_text(REMOTE_HTML, 200, "text/html; charset=utf-8")
            return
        if u.path == "/api/state":
            if not self._authorized(query):
                self._send_json({"error": "forbidden"}, 403)
                return
            self._send_json(self.session.snapshot())
            return
        self.send_error(404)

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        query = urllib.parse.parse_qs(u.query)
        if u.path != "/api/command":
            self.send_error(404)
            return
        if not self._authorized(query):
            self._send_json({"error": "forbidden"}, 403)
            return
        try:
            n = int(self.headers.get("Content-Length", "0") or 0)
            body = json.loads(self.rfile.read(n) or b"{}")
            action = body.get("action", "")
            value = body.get("value")
            snap = self.session.command(action, value)
            self._send_json(snap)
        except Exception as e:
            self._send_json({"error": str(e)}, 400)

    def _serve_video(self, head=False):
        path = self.session.file_path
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
        self.send_header("Content-Type", self.session.mime)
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


def pick_free_port(preferred=DEFAULT_PORT):
    for p in [preferred, 0]:
        try:
            s = socket.socket()
            s.bind(("0.0.0.0", p))
            port = s.getsockname()[1]
            s.close()
            return port
        except Exception:
            continue
    return preferred


# ---------------- CLI flow ----------------

def zenity_list(title, text, options, selected=0):
    """options: list of (value, label). Returns value or None."""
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


def pick_file():
    if shutil.which("zenity") and os.environ.get("DISPLAY"):
        r = run(["zenity", "--file-selection", "--title=Выберите видео для показа на ТВ",
                 "--file-filter=Видео | *.mkv *.mp4 *.avi *.mov *.m4v *.ts *.webm", "--file-filter=Все файлы | *"])
        if r.returncode == 0 and r.stdout.strip():
            return r.stdout.strip()
    while True:
        try:
            p = input("Путь к видеофайлу (или перетащи файл сюда): ").strip().strip("'\"")
            if p.startswith("file://"):
                p = urllib.parse.unquote(urllib.parse.urlparse(p).path)
            p = os.path.expanduser(p)
            if os.path.isfile(p):
                return p
            print("Файл не найден:", p)
        except (EOFError, KeyboardInterrupt):
            return None


def resolve_file_arg(arg, no_zenity=False):
    if arg:
        p = os.path.expanduser(arg)
        if os.path.isdir(p):
            files = []
            for ext in ("*.mkv", "*.mp4", "*.avi", "*.mov", "*.m4v", "*.ts", "*.webm"):
                files.extend(Path(p).glob(ext))
            files = sorted(files)
            if not files:
                raise RuntimeError("В папке нет видеофайлов.")
            print("Видео в папке:")
            for i, f in enumerate(files + [], 1):
                print(f"  [{i}] {f.name}")
            if len(files) == 1:
                return str(files[0])
            idx = choose_index("Выберите файл: ", len(files))
            return str(files[idx])
        return p
    if no_zenity:
        return None
    return pick_file()


def print_tracks(media):
    log("")
    log(f"Видео: {media['videos'][0].get('width')}x{media['videos'][0].get('height')} {media['videos'][0]['codec']}  длительность {format_time(media['duration'])}")
    log("Дорожки озвучки:")
    for i, a in enumerate(media["audios"]):
        log("  " + tramp_label(a, i, "audio"))
    log("Субтитры:")
    if not media["subs"]:
        log("  (нет)")
    for i, s in enumerate(media["subs"]):
        log("  " + tramp_label(s, i, "subtitle"))


def interactive_loop(session, server):
    print()
    log("Управление (вводите команду и Enter):")
    log("  p / пусто — пауза/продолжить, + / - — ±10 сек, s 12:34 — перемотка")
    log("  v 40 — громкость, m — без звука, i — статус, q — выход и стоп")
    log(f"Пульт на телефоне/ноуте: http://{pc_ip}:{port}/  (или {session.remote_url})")
    while True:
        try:
            cmd = input("> ").strip().lower()
        except (EOFError, KeyboardInterrupt):
            print()
            break
        if cmd in ("", "p", "pause", "play", " "):
            try:
                session.command("toggle_pause")
            except Exception as e:
                log("Ошибка:", e)
        elif cmd in ("+", "+10", "вправо"):
            try:
                session.command("seek_relative", 10)
            except Exception as e:
                log("Ошибка:", e)
        elif cmd in ("-", "-10", "влево"):
            try:
                session.command("seek_relative", -10)
            except Exception as e:
                log("Ошибка:", e)
        elif cmd.startswith("s "):
            sec = parse_time(cmd[2:].strip())
            try:
                session.command("seek", sec)
            except Exception as e:
                log("Ошибка:", e)
        elif cmd.startswith("v "):
            try:
                session.command("volume", int(cmd[2:].strip()))
            except Exception as e:
                log("Ошибка:", e)
        elif cmd == "m":
            try:
                session.command("toggle_mute")
            except Exception as e:
                log("Ошибка:", e)
        elif cmd == "i":
            st = session.snapshot()
            log(f"{st['state']}  {st['position']} / {format_time(st['duration'])}  громкость {st['volume']}  звук {'выкл' if st['muted'] else 'вкл'}")
        elif cmd in ("q", "quit", "exit", "стоп", "stop"):
            break
        else:
            log("Не понял. p — пауза, + / -, s 12:34, v 40, m, i, q")


def main():
    ap = argparse.ArgumentParser(description="Tasqua PC — показать локальный файл на DLNA-телевизоре с выбором озвучки и субтитров")
    ap.add_argument("file", nargs="?", help="видеофайл (или папка с сериями)")
    ap.add_argument("--audio", type=int, default=None, help="номер дорожки озвучки (с 1)")
    ap.add_argument("--subs", type=int, default=None, help="номер субтитра (1..N), 0 — выключить")
    ap.add_argument("--burn-subs", action="store_true", help="вжечь субтитры в видео (медленно, зато работает на любом ТВ)")
    ap.add_argument("--no-zenity", action="store_true", help="не открывать диалог выбора файла")
    ap.add_argument("--gui", action="store_true", help="выбор файла/дорожек через диалоги и пульт в браузере")
    ap.add_argument("--no-browser", action="store_true", help="не открывать пульт в браузере")
    ap.add_argument("--start-at", default=None, help="начать с позиции HH:MM:SS")
    args = ap.parse_args()

    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        log("Нужны ffmpeg и ffprobe: sudo apt install ffmpeg")
        return 1
    try:
        path = resolve_file_arg(args.file, args.no_zenity)
    except Exception as e:
        log("Ошибка:", e)
        return 1
    if not path or not os.path.isfile(path):
        log("Файл не выбран.")
        return 1
    path = os.path.abspath(path)
    try:
        media = probe_media(path)
    except Exception as e:
        log("Ошибка:", e)
        return 1
    if not media["audios"]:
        log("В файле нет звуковых дорожек.")
        return 1
    print_tracks(media)

    default_audio = next((i for i, a in enumerate(media["audios"]) if a["default"]), 0)
    interactive = sys.stdin.isatty() and not args.gui
    if args.audio is not None:
        if not (1 <= args.audio <= len(media["audios"])):
            log(f"--audio должен быть от 1 до {len(media['audios'])}")
            return 1
        audio_idx = args.audio - 1
    elif interactive:
        try:
            val = input(f"Выберите озвучку [1-{len(media['audios'])}] (Enter = {default_audio + 1}): ").strip()
        except (EOFError, KeyboardInterrupt):
            val = ""
        audio_idx = int(val) - 1 if val.isdigit() and 1 <= int(val) <= len(media["audios"]) else default_audio
    else:
        audio_vals = [str(i) for i in range(len(media["audios"]))]
        chosen = zenity_list("Озвучка", "Выберите дорожку озвучки:",
                             [(str(i), tramp_label(a, i, "audio")) for i, a in enumerate(media["audios"])], default_audio)
        audio_idx = int(chosen) if chosen is not None else default_audio

    if args.subs is not None:
        if not (0 <= args.subs <= len(media["subs"])):
            log(f"--subs должен быть от 0 до {len(media['subs'])}")
            return 1
        sub_choice = args.subs
    elif interactive:
        try:
            val = input(f"Субтитры: 0 — выкл" + (f", 1-{len(media['subs'])} — выбрать" if media["subs"] else "") + " (Enter = 0): ").strip()
        except (EOFError, KeyboardInterrupt):
            val = ""
        sub_choice = int(val) if val.isdigit() and 0 <= int(val) <= len(media["subs"]) else 0
    else:
        sub_opts = [("0", "Выключены")] + [(str(i + 1), tramp_label(s, i, "subtitle")) for i, s in enumerate(media["subs"])]
        chosen = zenity_list("Субтитры", "Субтитры:", sub_opts, 0) if media["subs"] else "0"
        if chosen is None:
            return 1
        sub_choice = int(chosen)
    sub_idx = None if sub_choice == 0 else sub_choice - 1

    burn = bool(args.burn_subs and sub_idx is not None)
    out_file, srt_file = cache_paths(path, audio_idx, sub_idx, burn)
    try:
        if sub_idx is not None and not srt_file.exists():
            extract_subtitle(path, media["subs"][sub_idx]["index"], srt_file)
        result = build_remux(path, media, audio_idx, sub_idx, burn, out_file, srt_file)
    except Exception as e:
        log("Ошибка подготовки:", e)
        return 1

    log("Ищу телевизор…")
    tv = None
    for _ in range(4):
        tv = discover_tv(2.0)
        if tv:
            break
        time.sleep(0.5)
    if not tv:
        log("Телевизор не найден. Проверьте, что ТВ включён и в той же Wi-Fi сети.")
        return 1
    log(f"Телевизор: {tv['name']} ({tv['ip']})")

    pc_ip = local_ip_for(tv["ip"])
    port = pick_free_port(DEFAULT_PORT)
    token = "".join(random.choice("0123456789abcdef") for _ in range(10))
    subs_token = "".join(random.choice("0123456789abcdef") for _ in range(10))
    title = Path(path).stem
    try:
        info = subprocess.check_output(
            ["ffprobe", "-v", "error", "-show_entries", "format_tags=title", "-of", "default=nw=1:nk=1", path],
            text=True,
        ).strip()
        if info:
            title = info
    except Exception:
        pass
    session = Session(tv, result, title, media["duration"], media, audio_idx, sub_idx, token, subs_token, srt_file, pc_ip=pc_ip, port=port)
    Handler.session = session
    httpd = http.server.ThreadingHTTPServer(("0.0.0.0", port), Handler)
    httpd.daemon_threads = True
    srv_thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    srv_thread.start()
    start_discovery_responder(session)
    poll_thread = threading.Thread(target=session.poll_loop, daemon=True)
    poll_thread.start()

    log(f"Видео: {session.video_url}")
    if session.sub_idx is not None:
        log(f"Субтитры: {session.sub_url}")
    log(f"Пульт на телефоне/ноуте: http://{pc_ip}:{port}/  (или {session.remote_url})")
    log("Включаю на телевизоре…")
    try:
        start_sec = parse_time(args.start_at) if args.start_at else 0
        session.cast(seek_to=format_time(start_sec) if start_sec > 0 else None)
    except Exception as e:
        log("Не удалось включить:", e)
        session.active = False
        httpd.shutdown()
        return 1
    time.sleep(1)
    try:
        log(f"Состояние ТВ: {tv_transport(tv)}")
    except Exception:
        pass

    def cleanup(sig=None, frame=None):
        try:
            session.active = False
            tv_stop(tv)
        except Exception:
            pass
        try:
            httpd.shutdown()
        except Exception:
            pass
        os._exit(0)

    signal.signal(signal.SIGINT, cleanup)
    signal.signal(signal.SIGTERM, cleanup)
    if interactive:
        interactive_loop(session, httpd)
    else:
        log(f"Пульт на этом компьютере: http://127.0.0.1:{port}/remote?key={session.key}")
        if args.gui and not args.no_browser:
            try:
                webbrowser.open(f"http://127.0.0.1:{port}/remote?key={session.key}")
            except Exception:
                pass
        while not session.exit_requested:
            time.sleep(0.5)
    session.active = False
    try:
        tv_stop(tv)
    except Exception:
        pass
    httpd.shutdown()
    log("Готово.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
