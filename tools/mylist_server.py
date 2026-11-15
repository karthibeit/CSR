#!/usr/bin/env python3
"""MyList server v9 — runs on Karthi's Raspberry Pi.

Serves a phone-friendly web app (home-screen icon, manifest) for
adding links, VERIFIES each pasted link before it joins the list
(HubCloud drive pages must load with a download button, Pixeldrain
files must exist, direct files must answer, other pages must load),
fetches the movie's POSTER when a link is added (title + year
lookup against IMDb's keyless suggestion data, strict exact match
only), backfills posters for older entries at startup, and serves
the plain-text list the MyList CloudStream plugin reads.
Each entry also carries a CATEGORY (movie / dubbed / series /
english) picked when the link is added and changeable on the web
page; the plugin shows one home row per category. The page
itself was redesigned in v5: card layout, posters, grouped
by category, quality chips.
The page is also reachable over the public internet through
Tailscale Funnel, so v6 adds a PIN lock: requests from the
home LAN or the tailnet are trusted and skip it, while public
(Funnel) requests must unlock with the PIN — set or changed
from the page itself, stored only as a salted hash — or carry
the CloudStream plugin's app token (a random secret in a file
next to this script, sent as a header by the plugin).
Data file: links.txt next to this script, one entry per line —
address|title|poster|category|size (trailing fields may be
omitted; size is the file size in bytes, learned when the link
is verified — v8. The page shows it as a chip next to the codec
chip, alongside audio/format chips parsed from the file name,
and a background pass backfills sizes for older entries).
v9 adds a SPEED CHECK on add and on Re-verify: HubCloud links
are resolved to their mirror servers (the same walk the
CloudStream plugin does), each server is sampled for a few
seconds from the Pi — the home network's own vantage point —
and ffprobe reads the file's real bitrate, so the card can
carry a speed chip (green / amber / red with a warning mark)
showing whether the fastest mirror can actually feed the
movie without buffering. Results live in speeds.json next to
this script, keyed by address; a background pass tests older
entries at startup.
"""
import base64
import http.cookiejar
import subprocess
import hashlib
import hmac
import html
import ipaddress
import json
import os
import re
import struct
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlparse

PORT = 8765
BASE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(BASE, "links.txt")
UA = {
    "User-Agent": "Mozilla/5.0 (Linux; Android 14; SM-S938B) "
                  "AppleWebKit/537.36 (KHTML, like Gecko) "
                  "Chrome/120.0.0.0 Mobile Safari/537.36"
}

# ---------------------------------------------------------------
# The list
# ---------------------------------------------------------------

def load_links():
    if not os.path.exists(DATA):
        return []
    out = []
    with open(DATA, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#"):
                out.append(line)
    return out


def save_links(links):
    with open(DATA, "w", encoding="utf-8") as f:
        for line in links:
            f.write(line + "\n")


CATEGORIES = ("movie", "dubbed", "series", "english")


def clean_category(value):
    v = (value or "").strip().lower()
    return v if v in CATEGORIES else "movie"


def split_entry(entry):
    parts = entry.split("|")
    url = parts[0].strip()
    title = parts[1].strip() if len(parts) > 1 else ""
    poster = parts[2].strip() if len(parts) > 2 else ""
    category = clean_category(parts[3]) if len(parts) > 3 else "movie"
    size = ""
    if len(parts) > 4 and parts[4].strip().isdigit():
        size = parts[4].strip()
    return url, title, poster, category, size


def join_entry(url, title, poster, category="movie", size=""):
    size = str(size) if str(size).isdigit() and int(size) > 0 else ""
    parts = [url, title or "", poster or "", clean_category(category)]
    if size:
        parts.append(size)
    elif parts[3] == "movie":
        parts.pop()
    while len(parts) > 1 and not parts[-1]:
        parts.pop()
    return "|".join(parts)


def display_title(entry):
    url, title, _, _, _ = split_entry(entry)
    if title:
        return title
    tail = unquote(url.split("?")[0].rstrip("/").rsplit("/", 1)[-1])
    return tail or url


# ---------------------------------------------------------------
# PIN lock + app token (public Funnel access)
# ---------------------------------------------------------------

PIN_FILE = os.path.join(BASE, "pin.txt")
TOKEN_FILE = os.path.join(BASE, "app_token.txt")
FAIL_WINDOW = 600
FAIL_LIMIT = 5
_unlock_fails = {}


def _pin_record():
    """(salt_hex, hash_hex) from pin.txt, or None when unset."""
    try:
        with open(PIN_FILE, encoding="utf-8") as f:
            salt, _, digest = f.read().strip().partition("$")
        if salt and digest:
            return salt, digest
    except Exception:
        pass
    return None


def pin_is_set():
    return _pin_record() is not None


def _hash_pin(salt_hex, pin):
    return hashlib.sha256(
        (salt_hex + ":" + pin).encode("utf-8")).hexdigest()


def check_pin(pin):
    rec = _pin_record()
    if rec is None:
        return False
    salt, digest = rec
    return hmac.compare_digest(_hash_pin(salt, pin), digest)


def set_pin(pin):
    salt = os.urandom(16).hex()
    with open(PIN_FILE, "w", encoding="utf-8") as f:
        f.write(salt + "$" + _hash_pin(salt, pin) + "\n")
    try:
        os.chmod(PIN_FILE, 0o600)
    except Exception:
        pass


def valid_pin_format(pin):
    return pin.isdigit() and 4 <= len(pin) <= 8


def auth_cookie_value():
    """Stateless unlock cookie, derived from the stored PIN
    hash — changing the PIN invalidates every old cookie."""
    rec = _pin_record()
    if rec is None:
        return None
    return hashlib.sha256(
        (rec[1] + "|mylist-auth").encode("utf-8")).hexdigest()


def app_token():
    try:
        with open(TOKEN_FILE, encoding="utf-8") as f:
            return f.read().strip()
    except Exception:
        return ""


_TRUSTED_NETS = [
    ipaddress.ip_network(n) for n in (
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
        "100.64.0.0/10", "fc00::/7", "fe80::/10",
    )
]


def is_trusted(ip):
    """Home LAN and tailnet sources skip the PIN. Loopback
    does NOT count: Tailscale Funnel forwards public visitors
    from 127.0.0.1, so loopback is the untrusted path. The
    nets are listed explicitly - ipaddress.is_private would
    also bless documentation/reserved ranges."""
    try:
        addr = ipaddress.ip_address(ip)
    except Exception:
        return False
    if addr.is_loopback:
        return False
    return any(addr in net for net in _TRUSTED_NETS)


def unlock_blocked(ip):
    now = time.time()
    fails = [t for t in _unlock_fails.get(ip, [])
             if now - t < FAIL_WINDOW]
    _unlock_fails[ip] = fails
    return len(fails) >= FAIL_LIMIT


def note_unlock_fail(ip):
    _unlock_fails.setdefault(ip, []).append(time.time())


def clear_unlock_fails(ip):
    _unlock_fails.pop(ip, None)


# ---------------------------------------------------------------
# Poster lookup (IMDb suggestion data, strict exact match)
# ---------------------------------------------------------------

JUNK_TOKENS = {
    "2160p", "1080p", "720p", "480p", "360p", "4k", "uhd",
    "bluray", "webdl", "webrip", "hdrip", "x264", "x265",
    "h264", "h265", "hevc", "aac", "ddp5", "atmos", "esub",
    "esubs", "nf", "amzn", "multi", "audio", "dubbed",
    "tamil", "telugu", "hindi", "malayalam", "kannada",
    "english", "com", "www", "xdmovies", "kmmovies",
}


def norm_title(s):
    return re.sub(r"\s+", " ", re.sub(r"[^a-z0-9]+", " ",
                                      s.lower())).strip()


def lookup_title(raw):
    t = re.sub(r"\.(mkv|mp4|avi|mov|webm)$", "", raw, flags=re.I)
    t = re.sub(r"[\[\({][^\]\)\}]*[\]\)\}]", " ", t)
    t = re.sub(r"[._\-]+", " ", t)
    kept = []
    for w in t.split():
        lw = w.lower()
        if re.fullmatch(r"(?:19|20)\d{2}", lw):
            break
        if lw in JUNK_TOKENS:
            break
        kept.append(w)
    return norm_title(" ".join(kept))


def year_of(raw):
    m = re.search(r"(?:19|20)\d{2}", raw)
    return int(m.group(0)) if m else None


def fetch_poster(title):
    """Poster URL for a display title, or "" — strict exact
    title + year match against IMDb's suggestion data; any
    failure simply means no poster."""
    try:
        lookup = lookup_title(title or "")
        if len(lookup) < 2:
            return ""
        year = year_of(title or "")
        url = ("https://v3.sg.media-imdb.com/suggestion/x/" +
               lookup.replace(" ", "%20") + ".json")
        req = urllib.request.Request(url, headers=dict(UA))
        with urllib.request.urlopen(req, timeout=10) as r:
            data = json.loads(r.read().decode("utf-8", "replace"))
        for e in data.get("d", []):
            img = (e.get("i") or {}).get("imageUrl")
            if not img:
                continue
            if e.get("qid") not in (None, "movie"):
                continue
            if norm_title(e.get("l", "")) != lookup:
                continue
            if year is not None and e.get("y") not in (None, year):
                continue
            return img
    except Exception:
        pass
    return ""


def backfill_posters():
    """Fill in posters for entries that lack one (runs in a
    background thread at startup; merges by address so it
    cannot clobber adds/deletes that happen meanwhile)."""
    try:
        wanted = {}
        for e in load_links():
            url, title, poster, _, _ = split_entry(e)
            if not poster:
                p = fetch_poster(display_title(e))
                if p:
                    wanted[url] = p
        if not wanted:
            return
        links = load_links()
        changed = False
        out = []
        for e in links:
            url, title, poster, category, size = split_entry(e)
            if not poster and url in wanted:
                e = join_entry(url, title, wanted[url], category, size)
                changed = True
            out.append(e)
        if changed:
            save_links(out)
    except Exception:
        pass


def backfill_sizes():
    """Learn file sizes for entries that lack one (background
    thread at startup; merges by address like the poster pass,
    so it cannot clobber adds/deletes that happen meanwhile)."""
    try:
        wanted = {}
        for e in load_links():
            url, _, _, _, size = split_entry(e)
            if not size:
                _, got, error = verify(url)
                if not error and got:
                    wanted[url] = str(got)
        if not wanted:
            return
        links = load_links()
        changed = False
        out = []
        for e in links:
            url, title, poster, category, size = split_entry(e)
            if not size and url in wanted:
                e = join_entry(url, title, poster, category,
                               wanted[url])
                changed = True
            out.append(e)
        if changed:
            save_links(out)
    except Exception:
        pass


# ---------------------------------------------------------------
# Link verification
# ---------------------------------------------------------------

def fetch(url, method="GET", ranged=False, timeout=15):
    req = urllib.request.Request(url, method=method, headers=dict(UA))
    if ranged:
        req.add_header("Range", "bytes=0-1023")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        body = r.read(65536) if method == "GET" else b""
        return r.status, r.headers, body


def page_title(text):
    m = re.search(r"<title>(.*?)</title>", text, re.S | re.I)
    if not m:
        return ""
    return html.unescape(m.group(1)).strip()


def size_from_text(text):
    """First '20.76 GB'-style size on a page, in bytes (the
    HubCloud drive page shows exactly one)."""
    m = re.search(r"([0-9]+(?:\.[0-9]+)?)\s*(GB|MB|KB)", text, re.I)
    if not m:
        return None
    mult = {"GB": 1024 ** 3, "MB": 1024 ** 2, "KB": 1024}[
        m.group(2).upper()]
    return int(float(m.group(1)) * mult)


def size_from_headers(headers):
    cr = headers.get("Content-Range") or ""
    m = re.search(r"/(\d+)\s*$", cr)
    if m:
        return int(m.group(1))
    cl = headers.get("Content-Length")
    if cl and cl.isdigit():
        return int(cl)
    return None


def verify(url):
    """Returns (title, size, error): title is a display name or
    None, size the file size in bytes or None when the host does
    not reveal one, error a human-readable reason or None when
    the link is good."""
    low = url.lower()
    host = urlparse(url).netloc.lower()
    try:
        if "hubcloud" in host and ("/drive/" in low or "/video/" in low):
            status, headers, body = fetch(url)
            text = body.decode("utf-8", "replace")
            title = page_title(text)
            if "just a moment" in title.lower():
                return None, None, ("HubCloud answered with a "
                                    "Cloudflare check - could not "
                                    "verify the link")
            if 'id="download"' not in text:
                return None, None, ("HubCloud page has no download "
                                    "button - the link looks dead")
            return (title or None), size_from_text(text), None
        if "hubdrive" in host:
            status, headers, body = fetch(url)
            text = body.decode("utf-8", "replace")
            if "hubcloud" not in text.lower():
                return None, None, ("HubDrive page did not lead "
                                    "to HubCloud")
            size = None
            m = re.search(r"https?://[^\s\"'<>]*hubcloud[^\s\"'<>]*"
                          r"(?:drive|video)/[A-Za-z0-9]+", text)
            if m:
                try:
                    _, hbody = fetch(m.group(0))[1:]
                    size = size_from_text(
                        hbody.decode("utf-8", "replace"))
                except Exception:
                    size = None
            return (page_title(text) or None), size, None
        if "pixeldrain.com" in host and "/u/" in low:
            fid = (url.split("/u/")[1].split("/")[0]
                   .split("?")[0])
            status, headers, body = fetch(
                "https://pixeldrain.com/api/file/" + fid + "/info")
            info = json.loads(body.decode("utf-8", "replace"))
            if info.get("success"):
                size = info.get("size")
                return info.get("name"), \
                    (int(size) if size else None), None
            return None, None, ("Pixeldrain says this file does "
                                "not exist")
        path = urlparse(url).path.lower()
        if path.endswith((".mkv", ".mp4", ".m3u8", ".avi", ".mov",
                          ".webm")):
            try:
                status, headers, body = fetch(url, method="HEAD")
            except Exception:
                status, headers, body = fetch(url, ranged=True)
            if status in (200, 206):
                tail = unquote(url.split("?")[0].rstrip("/")
                               .rsplit("/", 1)[-1])
                return (tail or None), size_from_headers(headers), None
            return None, None, "File server answered " + str(status)
        status, headers, body = fetch(url, ranged=True)
        if status in (200, 206):
            text = body.decode("utf-8", "replace")
            return (page_title(text) or None), None, None
        return None, None, "Site answered " + str(status)
    except urllib.error.HTTPError as e:
        return None, None, "Site answered " + str(e.code)
    except Exception as e:
        return None, None, "Could not reach the link (" + \
            e.__class__.__name__ + ")"


def size_text(size):
    """Bytes -> '20.76 GB' style text for API responses."""
    if not size:
        return ""
    size = float(size)
    for power, unit in ((3, "GB"), (2, "MB"), (1, "KB")):
        value = size / (1024 ** power)
        if value >= 1:
            return ("%.2f" % value).rstrip("0").rstrip(".") + \
                " " + unit
    return str(int(size)) + " B"


# ---------------------------------------------------------------
# Speed check (v9): resolve mirrors, sample each, compare with
# the file's real bitrate from ffprobe.
# ---------------------------------------------------------------

SPEEDS_FILE = os.path.join(BASE, "speeds.json")
_speeds_lock = threading.Lock()


def load_speeds():
    try:
        with open(SPEEDS_FILE, encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def store_speed(url, record):
    with _speeds_lock:
        data = load_speeds()
        if record is None:
            data.pop(url, None)
        else:
            data[url] = record
        tmp = SPEEDS_FILE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f)
        os.replace(tmp, SPEEDS_FILE)


def _opener(no_redirect=False):
    cj = http.cookiejar.CookieJar()
    handlers = [urllib.request.HTTPCookieProcessor(cj)]
    if no_redirect:
        class _NoRedir(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg,
                                   headers, newurl):
                return None
        handlers.append(_NoRedir())
    return urllib.request.build_opener(*handlers)


def _get(opener, url, referer=None, timeout=15):
    headers = dict(UA)
    if referer:
        headers["Referer"] = referer
    req = urllib.request.Request(url, headers=headers)
    with opener.open(req, timeout=timeout) as r:
        return r.status, r.headers, r.read(), r.url


def _server_name(text):
    t = re.sub(r"\s+", " ", text or "").strip()
    m = re.search(r"\[(.*?)\]", t)
    if m:
        t = m.group(1)
    low = t.lower()
    for key, label in (("fsl", "FSL"), ("10gbps", "10Gbps"),
                       ("buzz", "Buzz"), ("pixel", "Pixel"),
                       ("s3", "S3"), ("mega", "Mega")):
        if key in low:
            return label
    return t[:24] or "Server"


def resolve_servers(url):
    """[(name, stream_url)] for the mirrors behind a list URL —
    the same walk the CloudStream plugin does for HubCloud.
    Servers that cannot be turned into a byte stream from a
    plain client (Buzz's script gate, pixeldrain.dev) are
    skipped; an empty list means untestable."""
    low = url.lower()
    host = urlparse(url).netloc.lower()
    try:
        if "hubdrive" in host:
            _, _, body, _ = _get(_opener(), url)
            text = body.decode("utf-8", "replace")
            m = re.search(r"https?://[^\s\"'<>]*hubcloud[^\s\"'<>]*"
                          r"(?:drive|video)/[A-Za-z0-9]+", text)
            return resolve_servers(m.group(0)) if m else []
        if "hubcloud" in host and ("/drive/" in low or
                                   "/video/" in low):
            opener = _opener()
            _, _, body, _ = _get(opener, url)
            text = body.decode("utf-8", "replace")
            m = (re.search(r'id="download"[^>]*href="([^"]+)"',
                           text) or
                 re.search(r'href="([^"]+)"[^>]*id="download"',
                           text))
            if not m:
                return []
            gamer = m.group(1)
            if not gamer.startswith("http"):
                base = re.match(r"^(https?://[^/]+)", url).group(1)
                gamer = base + "/" + gamer.lstrip("/")
            _, _, gbody, _ = _get(opener, gamer)
            gtext = gbody.decode("utf-8", "replace")
            out = []
            anchors = re.findall(
                r'<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>',
                gtext, re.S)
            for href, atext in anchors:
                label = re.sub(r"<[^>]+>", " ",
                               atext).strip()
                llow = label.lower()
                if "download" not in llow and \
                        "watch online" not in llow:
                    continue
                name = _server_name(label)
                hlow = href.lower()
                if "buzz" in hlow or "fuckingfast" in hlow:
                    try:
                        req = urllib.request.Request(
                            href.rstrip("/") + "/download",
                            headers={**UA, "Referer": href})
                        with _opener(no_redirect=True).open(
                                req, timeout=12) as r:
                            direct = r.headers.get("hx-redirect")
                    except urllib.error.HTTPError as e:
                        direct = e.headers.get("hx-redirect")
                    except Exception:
                        direct = None
                    out.append((name, direct))
                    continue
                if "pixeldrain.com" in hlow and "/u/" in hlow:
                    fid = (href.split("/u/")[1].split("/")[0]
                           .split("?")[0])
                    out.append((name, "https://pixeldrain.com"
                                      "/api/file/" + fid))
                    continue
                if "pixeldrain" in hlow:
                    out.append((name, None))
                    continue
                if "?u=" in hlow and "watch" in label.lower():
                    try:
                        token = href.split("?u=")[1].split("&")[0]
                        decoded = base64.b64decode(
                            token + "=" * (-len(token) % 4)
                        ).decode("utf-8", "replace")
                        if decoded.startswith("http"):
                            out.append((name, decoded))
                    except Exception:
                        pass
                    continue
                if "pixel." in hlow:
                    try:
                        _, ph, _, pfinal = _get(opener, href,
                                                referer=gamer,
                                                timeout=12)
                        ctype = (ph.get("Content-Type") or "")
                        stream = None
                        if "dl.php?link=" in pfinal:
                            # Interstitial wrapping the real file
                            # address (a signed Google host).
                            q = urllib.parse.urlparse(
                                pfinal).query
                            link = urllib.parse.parse_qs(
                                q).get("link", [""])[0]
                            if link.startswith("http"):
                                stream = link
                        elif pfinal != href and (
                                ".mkv" in pfinal.lower() or
                                ".mp4" in pfinal.lower() or
                                ctype.startswith("video")):
                            stream = pfinal
                        out.append((name, stream))
                    except Exception:
                        out.append((name, None))
                    continue
                out.append((name, href))
            seen = set()
            uniq = []
            for name, su in out:
                if su is None or su not in seen:
                    if su is not None:
                        seen.add(su)
                    uniq.append((name, su))
            return uniq[:5]
        if "pixeldrain.com" in host and "/u/" in low:
            fid = (url.split("/u/")[1].split("/")[0].split("?")[0])
            return [("Pixeldrain",
                     "https://pixeldrain.com/api/file/" + fid)]
        if "googleusercontent.com" in host:
            return [(host.replace("www.", ""), url)]
        path = urlparse(url).path.lower()
        if path.endswith((".mkv", ".mp4", ".avi", ".mov", ".webm")):
            return [(host.replace("www.", ""), url)]
    except Exception:
        return []
    return []


def measure_speed(url, seconds=5.0, cap=10_000_000):
    """Mbps from a timed ranged read, or None."""
    headers = dict(UA)
    headers["Range"] = "bytes=0-"
    req = urllib.request.Request(url, headers=headers)
    total = 0
    start = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            while True:
                chunk = r.read(262144)
                if not chunk:
                    break
                total += len(chunk)
                if total >= cap or \
                        time.monotonic() - start >= seconds:
                    break
    except Exception:
        if total == 0:
            return None
    elapsed = time.monotonic() - start
    if elapsed <= 0 or total < 50_000:
        return None
    return total * 8 / elapsed / 1_000_000.0


def probe_need(stream_url):
    """The file's average bitrate in Mbps, via ffprobe with a
    small probe (a full probe crawls on a slow server)."""
    try:
        out = subprocess.run(
            ["ffprobe", "-v", "error", "-probesize", "300000",
             "-analyzeduration", "300000",
             "-headers", "User-Agent: Mozilla/5.0\r\n",
             "-show_format", "-of", "json", stream_url],
            capture_output=True, text=True, timeout=35)
        fmt = json.loads(out.stdout).get("format", {})
        if fmt.get("bit_rate"):
            return int(fmt["bit_rate"]) / 1_000_000.0
        if fmt.get("duration") and fmt.get("size"):
            return int(fmt["size"]) * 8 / \
                float(fmt["duration"]) / 1_000_000.0
    except Exception:
        pass
    return None


def mbps_text(value):
    if value is None:
        return "—"
    if value >= 10:
        return str(int(round(value))) + "M"
    return ("%.1f" % value).rstrip("0").rstrip(".") + "M"


def speedtest(url):
    """Resolve, probe and sample; store and return the record,
    or None when the link could not be resolved at all."""
    servers = resolve_servers(url)
    if not servers:
        if "gofile" in url.lower():
            rec = {"best": None, "bestName": "", "need": None,
                   "verdict": "untestable", "servers": {},
                   "at": int(time.time())}
            store_speed(url, rec)
            return rec
        return None
    streams = [(n, u) for n, u in servers if u]
    need = None
    for _, stream_url in streams[:2]:
        need = probe_need(stream_url)
        if need:
            break
    results = {}
    for name, stream_url in servers:
        results[name] = measure_speed(stream_url) \
            if stream_url else None
    measured = {k: v for k, v in results.items() if v}
    if measured:
        best_name = max(measured, key=measured.get)
        best = measured[best_name]
        if need:
            ratio = best / need
            verdict = "ok" if ratio >= 2 else \
                "tight" if ratio >= 1.15 else "slow"
        else:
            verdict = "unknown"
    else:
        best_name, best, verdict = "", None, "unknown"
    rec = {"best": round(best, 2) if best else None,
           "bestName": best_name,
           "need": round(need, 2) if need else None,
           "verdict": verdict,
           "servers": {k: (round(v, 2) if v else None)
                       for k, v in results.items()},
           "at": int(time.time())}
    store_speed(url, rec)
    return rec


def speed_summary(rec):
    if not rec:
        return ""
    if rec.get("verdict") == "untestable":
        return "speed not testable for this host"
    parts = []
    for name, value in (rec.get("servers") or {}).items():
        parts.append(name + " " + mbps_text(value))
    text = " · ".join(parts)
    if rec.get("best"):
        text += " — fastest " + mbps_text(rec["best"])
        if rec.get("need"):
            text += " vs needed " + mbps_text(rec["need"])
        text += {"ok": " — should play fine",
                 "tight": " — tight, may buffer in heavy scenes",
                 "slow": " — too slow, will buffer",
                 "unknown": ""}.get(rec.get("verdict") or "", "")
    return text


def backfill_speeds():
    """Speed-test entries that have no record yet (background
    thread at startup, sequential on purpose)."""
    try:
        speeds = load_speeds()
        for e in load_links():
            url = split_entry(e)[0]
            if url not in speeds:
                try:
                    if speedtest(url):
                        speeds = load_speeds()
                except Exception:
                    pass
                time.sleep(1)
    except Exception:
        pass


# ---------------------------------------------------------------
# App icon (drawn, no image files needed)
# ---------------------------------------------------------------

def make_png(size):
    rows = []
    for y in range(size):
        row = bytearray(b"\x00")
        fy = y / size
        for x in range(size):
            fx = x / size
            in_tri = False
            if 0.34 <= fx <= 0.70:
                half = (fx - 0.34) / 0.36 * 0.26
                if abs(fy - 0.5) <= 0.26 - half:
                    in_tri = True
            if in_tri:
                row += bytes((255, 209, 0, 255))
            else:
                row += bytes((24, 26, 32, 255))
        rows.append(bytes(row))
    raw = b"".join(rows)

    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        c += struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
        return c

    ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) +
            chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


ICON192 = make_png(192)
ICON512 = make_png(512)

MANIFEST = json.dumps({
    "name": "MyList",
    "short_name": "MyList",
    "start_url": "/",
    "scope": "/",
    "display": "standalone",
    "background_color": "#0e1013",
    "theme_color": "#0e1013",
    "icons": [
        {"src": "/icon-192.png", "sizes": "192x192",
         "type": "image/png"},
        {"src": "/icon-512.png", "sizes": "512x512",
         "type": "image/png"},
    ],
})

SW = (
    "const C='mylist-v9';"
    "self.addEventListener('install',e=>{e.waitUntil("
    "caches.open(C).then(c=>c.addAll(['/',"
    "'/manifest.webmanifest','/icon-192.png','/icon-512.png']))"
    ".then(()=>self.skipWaiting()))});"
    "self.addEventListener('fetch',e=>{"
    "if(e.request.method!=='GET')return;"
    "e.respondWith(fetch(e.request).catch(()=>"
    "caches.match(e.request)))});"
)

PAGE = r"""<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="theme-color" content="#0e1013">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black">
<link rel="manifest" href="/manifest.webmanifest">
<link rel="icon" href="/icon-192.png">
<title>MyList</title>
<style>
:root{--bg:#0e1013;--card:#1a1d23;--card2:#22252d;--line:#2b2f38;
--txt:#f2f3f5;--mut:#9aa3af;--dim:#6f7683;--acc:#ffd100;--ink:#161616}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--txt);
font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;
-webkit-font-smoothing:antialiased}
.wrap{max-width:680px;margin:0 auto;padding:0 14px 30px}
.top{display:flex;align-items:center;gap:10px;padding:18px 2px 12px}
.top img{width:34px;height:34px;border-radius:9px}
.top h1{font-size:1.35rem;margin:0;font-weight:700}
.pill{margin-left:auto;background:var(--card2);color:var(--mut);
border:1px solid var(--line);padding:.28em .75em;border-radius:999px;
font-size:.85rem}
.addcard{background:var(--card);border:1px solid var(--line);
border-radius:16px;padding:14px;box-shadow:0 8px 22px rgba(0,0,0,.35)}
input[type=url]{width:100%;padding:.8em .9em;font-size:1rem;
border-radius:12px;border:1px solid var(--line);
background:#101216;color:var(--txt)}
input[type=url]::placeholder{color:#5f6672}
input[type=url]:focus{outline:2px solid var(--acc);
border-color:transparent}
.row{display:flex;gap:10px;margin-top:10px}
select{border:1px solid var(--line);background:var(--card2);
color:var(--txt);border-radius:12px;padding:.68em .7em;font-size:.95rem}
.row select{flex:1;min-width:0}
#addbtn{flex:0 0 auto;background:var(--acc);color:var(--ink);
font-weight:700;border:0;border-radius:12px;padding:.68em 1.25em;
font-size:1rem}
#addbtn:disabled{opacity:.55}
#status{margin:12px 2px 0;font-size:.95rem;min-height:1.15em}
.ok{color:#7dd87d}.bad{color:#ff8080}
.sec{display:flex;align-items:baseline;gap:8px;margin:24px 2px 10px}
.sec h2{font-size:1.02rem;margin:0;font-weight:700}
.sec span{color:var(--mut);font-size:.85rem}
.list{display:flex;flex-direction:column;gap:10px}
.item{display:flex;gap:12px;background:var(--card);
border:1px solid var(--line);border-radius:16px;padding:10px}
.poster{width:52px;height:78px;border-radius:10px;object-fit:cover;
flex:0 0 auto;background:#0b0d10}
.noposter{display:flex;align-items:center;justify-content:center;
color:var(--acc);font-size:1.25rem;
background:linear-gradient(160deg,#262a33,#131519)}
.main{flex:1;min-width:0}
.ttl{font-weight:600;font-size:.97rem;line-height:1.35;
display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;
overflow:hidden;word-break:break-word}
.meta{display:flex;flex-wrap:wrap;gap:6px;margin-top:6px}
.chip{background:var(--card2);border:1px solid var(--line);
color:var(--mut);font-size:.72rem;padding:.16em .55em;
border-radius:999px}
.chip.spd-ok{color:#7dd87d;border-color:#2e4a2e}
.chip.spd-tight{color:#ffd97d;border-color:#4a4028}
.chip.spd-slow{color:#ff8080;border-color:#54302e}
.url{color:var(--dim);font-size:.75rem;margin-top:6px;
white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.ctrl{display:flex;gap:8px;margin-top:10px}
.ctrl select{flex:1;min-width:0;border-radius:10px;
padding:.5em .6em;font-size:.9rem}
.rm{background:transparent;border:1px solid #54302e;color:#ff8f8f;
border-radius:10px;padding:.5em .95em;font-size:.9rem;font-weight:600}
.rm:active{background:#38211f}
.ctrl2{display:flex;gap:8px;margin-top:8px}
.cbtn{flex:1;background:var(--card2);border:1px solid var(--line);
color:var(--txt);border-radius:10px;padding:.5em .6em;
font-size:.9rem;font-weight:600}
.cbtn:active{background:#262b34}
.cbtn:disabled{opacity:.55}
.vstat{font-size:.85rem;margin-top:8px;min-height:1em;
word-break:break-word}
.empty{color:var(--mut);text-align:center;padding:28px 12px;
border:1px dashed var(--line);border-radius:16px;margin-top:14px}
.pinsec{margin-top:26px;background:var(--card);
border:1px solid var(--line);border-radius:16px;padding:12px 14px}
.pinsec summary{cursor:pointer;font-weight:600}
.pinsec p{color:var(--mut);font-size:.88rem;margin:.6em 0}
.pinsec input{width:100%;padding:.7em .9em;font-size:1rem;
border-radius:12px;border:1px solid var(--line);
background:#101216;color:var(--txt);margin-top:8px}
.pinsec button{margin-top:10px;background:var(--card2);
color:var(--txt);border:1px solid var(--line);border-radius:12px;
padding:.6em 1.1em;font-size:.95rem;font-weight:600}
</style></head>
<body>
<div class="wrap">
<div class="top"><img src="/icon-192.png" alt="">
<h1>MyList</h1><div class="pill"><span id="count">0</span> links</div></div>
<form id="addform" class="addcard">
<input type="url" id="url" placeholder="Paste a HubCloud or video link" required>
<div class="row">
<select id="cat">
<option value="movie">Movies</option>
<option value="dubbed">Dubbed</option>
<option value="series">Web Series</option>
<option value="english">English</option>
</select>
<button type="submit" id="addbtn">Verify &amp; Add</button>
</div>
</form>
<div id="status"></div>
<div id="list"></div>
<!--PINSECTION-->
</div>
<script>
function esc(s){return (s||"").replace(/&/g,"&amp;").replace(/</g,"&lt;")}
function setStatus(msg, ok){
  var el=document.getElementById("status");
  el.innerHTML=msg; el.className=ok?"ok":"bad";
}
function pretty(t){
  return (t||"").replace(/\.(mkv|mp4|avi|mov|webm)$/i,"")
    .replace(/[._]+/g," ").replace(/\s+/g," ").trim();
}
function chips(t){
  var out=[]; t=t||"";
  var y=t.match(/(?:19|20)\d{2}/); if(y) out.push(y[0]);
  var q=t.match(/2160p|1080p|720p|480p|360p/i);
  if(q) out.push(q[0].toUpperCase());
  if(/h\.?265|hevc/i.test(t)) out.push("H.265");
  else if(/h\.?264/i.test(t)) out.push("H.264");
  return out;
}
function fmtSize(b){
  if(!b) return "";
  var units=[["GB",1073741824],["MB",1048576],["KB",1024]];
  for(var i=0;i<units.length;i++){
    if(b>=units[i][1])
      return (Math.round(b/units[i][1]*100)/100)+" "+units[i][0];
  }
  return b+" B";
}
function audioChip(t){
  t=t||"";
  if(/ddp\s?5[ .]?1|dd\+?\s?5\.1/i.test(t)) return "DDP 5.1";
  if(/truehd/i.test(t)) return "TrueHD";
  if(/dts[- ]?hd/i.test(t)) return "DTS-HD";
  if(/dts/i.test(t)) return "DTS";
  if(/atmos/i.test(t)) return "Atmos";
  if(/ddp|dd\+|eac-?3/i.test(t)) return "DD+";
  if(/aac/i.test(t)) return "AAC";
  if(/ac-?3/i.test(t)) return "AC3";
  return "";
}
function extChip(t){
  var m=(t||"").match(/\.(mkv|mp4|avi|mov|webm)\s*$/i);
  return m?m[1].toUpperCase():"";
}
function fmtMbps(v){
  if(!v) return "";
  if(v>=10) return Math.round(v)+"M";
  return (Math.round(v*10)/10)+"M";
}
function card(it, i){
  var d=document.createElement("div"); d.className="item";
  if(it.poster){
    var im=document.createElement("img");
    im.className="poster"; im.src=it.poster; im.alt="";
    im.loading="lazy"; d.appendChild(im);
  } else {
    var ph=document.createElement("div");
    ph.className="poster noposter"; ph.textContent="\u25B6";
    d.appendChild(ph);
  }
  var main=document.createElement("div"); main.className="main";
  var ttl=document.createElement("div"); ttl.className="ttl";
  ttl.textContent=pretty(it.title); ttl.title=it.title;
  main.appendChild(ttl);
  var cs=chips(it.title);
  var sz=fmtSize(it.size); if(sz) cs.push(sz);
  var au=audioChip(it.title); if(au) cs.push(au);
  var ex=extChip(it.title); if(ex) cs.push(ex);
  if(cs.length || it.speed){
    var meta=document.createElement("div"); meta.className="meta";
    cs.forEach(function(c){
      var s=document.createElement("span"); s.className="chip";
      s.textContent=c; meta.appendChild(s);
    });
    if(it.speed && it.speed.best){
      var sp=document.createElement("span");
      sp.className="chip spd-"+(it.speed.verdict||"unknown");
      sp.textContent="\u2193"+fmtMbps(it.speed.best)+
        (it.speed.verdict==="slow"?" \u26a0":"");
      meta.appendChild(sp);
    }
    main.appendChild(meta);
  }
  var u=document.createElement("div"); u.className="url";
  u.textContent=it.url; main.appendChild(u);
  var ctrl=document.createElement("div"); ctrl.className="ctrl";
  var sel=document.createElement("select");
  [["movie","Movies"],["dubbed","Dubbed"],
   ["series","Web Series"],["english","English"]].forEach(function(c){
    var o=document.createElement("option");
    o.value=c[0]; o.textContent=c[1];
    if(it.category===c[0]) o.selected=true;
    sel.appendChild(o);
  });
  sel.onchange=function(){ categorize(i, sel.value); };
  ctrl.appendChild(sel);
  var b=document.createElement("button");
  b.className="rm"; b.textContent="Remove";
  b.onclick=function(){ del(i); };
  ctrl.appendChild(b);
  var ctrl2=document.createElement("div"); ctrl2.className="ctrl2";
  var cb=document.createElement("button");
  cb.className="cbtn"; cb.textContent="Copy link";
  cb.onclick=function(){ copyLink(it.url, cb); };
  ctrl2.appendChild(cb);
  var vb=document.createElement("button");
  vb.className="cbtn"; vb.textContent="Re-verify";
  ctrl2.appendChild(vb);
  var vs=document.createElement("div"); vs.className="vstat";
  vb.onclick=function(){ recheck(i, vb, vs); };
  main.appendChild(ctrl);
  main.appendChild(ctrl2);
  main.appendChild(vs);
  d.appendChild(main);
  return d;
}
function render(items){
  document.getElementById("count").textContent=items.length;
  var host=document.getElementById("list"); host.innerHTML="";
  if(!items.length){
    var e=document.createElement("div"); e.className="empty";
    e.textContent="Your list is empty - paste a link above " +
      "to add the first one.";
    host.appendChild(e); return;
  }
  [["movie","Movies"],["dubbed","Dubbed"],
   ["series","Web Series"],["english","English"]].forEach(function(g){
    var mine=[];
    items.forEach(function(it, i){
      if((it.category||"movie")===g[0]) mine.push([it, i]);
    });
    if(!mine.length) return;
    var sec=document.createElement("div"); sec.className="sec";
    var h=document.createElement("h2"); h.textContent=g[1];
    sec.appendChild(h);
    var n=document.createElement("span");
    n.textContent=mine.length; sec.appendChild(n);
    host.appendChild(sec);
    var list=document.createElement("div"); list.className="list";
    mine.forEach(function(pair){ list.appendChild(card(pair[0], pair[1])); });
    host.appendChild(list);
  });
}
function refresh(){
  fetch("/list.json").then(function(r){return r.json()})
    .then(render).catch(function(){});
}
function copyLink(url, btn){
  function done(){
    var old=btn.textContent; btn.textContent="Copied \u2713";
    setTimeout(function(){ btn.textContent=old; }, 1500);
  }
  if(navigator.clipboard && navigator.clipboard.writeText){
    navigator.clipboard.writeText(url).then(done).catch(function(){
      legacyCopy(url); done();
    });
  } else { legacyCopy(url); done(); }
}
function legacyCopy(url){
  var ta=document.createElement("textarea");
  ta.value=url; ta.style.position="fixed"; ta.style.opacity="0";
  document.body.appendChild(ta); ta.select();
  try{ document.execCommand("copy"); }catch(e){}
  document.body.removeChild(ta);
}
function recheck(i, btn, out){
  btn.disabled=true; var old=btn.textContent;
  btn.textContent="Checking..."; out.textContent=""; out.className="vstat";
  fetch("/recheck",{method:"POST",
    headers:{"Content-Type":"application/x-www-form-urlencoded"},
    body:"index="+i})
  .then(function(r){return r.json()})
  .then(function(res){
    btn.disabled=false; btn.textContent=old;
    if(res.alive){
      out.textContent="\u2713 Alive - "+(res.detail||"link is working")+
        (res.size?" \u00b7 "+res.size:"")+
        (res.speed?" \u00b7 "+res.speed:"");
      out.className="vstat ok";
    } else {
      out.textContent="\u2717 Dead - "+
        (res.detail||res.error||"link did not answer");
      out.className="vstat bad";
    }
  }).catch(function(){
    btn.disabled=false; btn.textContent=old;
    out.textContent="Could not reach the Pi server";
    out.className="vstat bad";
  });
}
function del(i){
  fetch("/delete",{method:"POST",
    headers:{"Content-Type":"application/x-www-form-urlencoded"},
    body:"index="+i}).then(refresh);
}
function categorize(i, cat){
  fetch("/categorize",{method:"POST",
    headers:{"Content-Type":"application/x-www-form-urlencoded"},
    body:"index="+i+"&category="+encodeURIComponent(cat)})
  .then(refresh);
}
document.getElementById("addform").addEventListener("submit",
function(ev){
  ev.preventDefault();
  var u=document.getElementById("url").value.trim();
  if(!u) return;
  var btn=document.getElementById("addbtn");
  btn.disabled=true;
  setStatus("Checking the link and testing speed - " +
    "this can take up to a minute...", true);
  fetch("/add",{method:"POST",
    headers:{"Content-Type":"application/x-www-form-urlencoded"},
    body:"url="+encodeURIComponent(u)+
      "&category="+encodeURIComponent(
        document.getElementById("cat").value)})
  .then(function(r){return r.json()})
  .then(function(res){
    btn.disabled=false;
    if(res.ok){
      setStatus("Added: "+esc(pretty(res.title))+
        (res.speed?" - "+esc(res.speed):""), true);
      document.getElementById("url").value="";
    } else {
      setStatus("Not added: "+esc(res.error||"unknown error"), false);
    }
    refresh();
  }).catch(function(){
    btn.disabled=false;
    setStatus("Could not reach the Pi server", false);
  });
});
if("serviceWorker" in navigator &&
   window.location.protocol==="https:"){
  navigator.serviceWorker.register("/sw.js").catch(function(){});
}
refresh();
</script>
</body></html>"""

PIN_PAGE = r"""<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="theme-color" content="#0e1013">
<link rel="icon" href="/icon-192.png">
<title>MyList - locked</title>
<style>
body{margin:0;background:#0e1013;color:#f2f3f5;
font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
.box{max-width:340px;margin:14vh auto 0;padding:0 16px;
text-align:center}
img{width:64px;height:64px;border-radius:16px}
h1{font-size:1.3rem;margin:.5em 0 .2em}
p{color:#9aa3af;font-size:.95rem}
.err{color:#ff8080;min-height:1.2em;margin-top:10px}
input{width:100%;padding:.8em;font-size:1.3rem;text-align:center;
letter-spacing:.4em;border-radius:12px;border:1px solid #2b2f38;
background:#101216;color:#f2f3f5;margin-top:10px}
button{width:100%;margin-top:12px;background:#ffd100;
color:#161616;font-weight:700;border:0;border-radius:12px;
padding:.8em;font-size:1.05rem}
</style></head>
<body><div class="box">
<img src="/icon-192.png" alt="">
<h1>MyList is locked</h1>
<p>Enter the PIN to open your list.</p>
<form method="post" action="/unlock">
<input type="password" name="pin" inputmode="numeric"
pattern="[0-9]*" autocomplete="off" autofocus>
<div class="err">%ERROR%</div>
<button type="submit">Unlock</button>
</form>
</div></body></html>"""

SETUP_PAGE = r"""<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="theme-color" content="#0e1013">
<link rel="icon" href="/icon-192.png">
<title>MyList - setup</title>
<style>
body{margin:0;background:#0e1013;color:#f2f3f5;
font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
.box{max-width:340px;margin:14vh auto 0;padding:0 16px;
text-align:center}
img{width:64px;height:64px;border-radius:16px}
h1{font-size:1.3rem;margin:.5em 0 .2em}
p{color:#9aa3af;font-size:.95rem;line-height:1.5}
</style></head>
<body><div class="box">
<img src="/icon-192.png" alt="">
<h1>One step left</h1>
<p>MyList has no PIN yet, so the public link stays closed.
Open this page from your home network - the Pi's home
address - and set a PIN at the bottom of the page.</p>
</div></body></html>"""

MSG_PAGE = r"""<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="theme-color" content="#0e1013">
<title>MyList</title>
<style>
body{margin:0;background:#0e1013;color:#f2f3f5;
font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
.box{max-width:340px;margin:14vh auto 0;padding:0 16px;
text-align:center}
p{line-height:1.5}
a{color:#ffd100}
</style></head>
<body><div class="box">
<p>%MSG%</p>
<p><a href="/">Back to MyList</a></p>
</div></body></html>"""


def pin_section_html():
    if pin_is_set():
        state = "PIN lock: on"
        note = ("The public link asks for this PIN. Home Wi-Fi "
                "and the CloudStream plugin skip it.")
        btn = "Change PIN"
    else:
        state = "PIN lock: off"
        note = ("No PIN yet - anyone with the public link can "
                "see and change your list. Set one now.")
        btn = "Set PIN"
    return (
        '<details class="pinsec"><summary>' + state + "</summary>"
        "<p>" + note + "</p>"
        '<form method="post" action="/setpin">'
        '<input type="password" name="pin" inputmode="numeric" '
        'pattern="[0-9]*" autocomplete="off" '
        'placeholder="New PIN (4-8 digits)">'
        '<input type="password" name="pin2" inputmode="numeric" '
        'pattern="[0-9]*" autocomplete="off" '
        'placeholder="Repeat the PIN">'
        '<button type="submit">' + btn + "</button>"
        "</form></details>"
    )


# ---------------------------------------------------------------
# HTTP handler
# ---------------------------------------------------------------

class Handler(BaseHTTPRequestHandler):
    def _send(self, body, ctype="text/html; charset=utf-8",
              code=200, headers=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _json(self, obj, code=200):
        self._send(json.dumps(obj), "application/json", code)

    def _cookie_ok(self):
        want = auth_cookie_value()
        if not want:
            return False
        cookies = self.headers.get("Cookie") or ""
        for part in cookies.split(";"):
            name, _, value = part.strip().partition("=")
            if name == "ml_auth" and \
                    hmac.compare_digest(value, want):
                return True
        return False

    def _authed(self):
        if is_trusted(self.client_address[0]):
            return True
        tok = self.headers.get("X-App-Token") or ""
        real = app_token()
        if real and tok and hmac.compare_digest(tok, real):
            return True
        return self._cookie_ok()

    def _gate(self, api=False):
        """True when the request may proceed; otherwise the
        gate response has already been sent."""
        if self._authed():
            return True
        if api:
            self._json({"ok": False, "error": "PIN required"}, 401)
        elif pin_is_set():
            self._send(PIN_PAGE.replace("%ERROR%", ""))
        else:
            self._send(SETUP_PAGE, code=403)
        return False

    def _redirect_home(self, with_cookie=False):
        headers = {"Location": "/"}
        if with_cookie:
            value = auth_cookie_value()
            if value:
                headers["Set-Cookie"] = (
                    "ml_auth=" + value + "; Path=/; "
                    "Max-Age=7776000; HttpOnly; SameSite=Lax")
        self._send("", code=303, headers=headers)

    def _unlock(self, form):
        ip = self.client_address[0]
        if unlock_blocked(ip):
            self._send(PIN_PAGE.replace(
                "%ERROR%",
                "Too many wrong tries - wait a few minutes."))
            return
        pin = (form.get("pin") or [""])[0].strip()
        if check_pin(pin):
            clear_unlock_fails(ip)
            self._redirect_home(with_cookie=True)
        else:
            note_unlock_fail(ip)
            self._send(PIN_PAGE.replace("%ERROR%", "Wrong PIN."))

    def _setpin(self, form):
        ip = self.client_address[0]
        if not pin_is_set() and not is_trusted(ip):
            self._send(SETUP_PAGE, code=403)
            return
        if pin_is_set() and not (is_trusted(ip) or
                                 self._cookie_ok()):
            self._json({"ok": False, "error": "PIN required"}, 401)
            return
        pin = (form.get("pin") or [""])[0].strip()
        pin2 = (form.get("pin2") or [""])[0].strip()
        if not valid_pin_format(pin):
            self._send(MSG_PAGE.replace(
                "%MSG%", "The PIN must be 4 to 8 digits."),
                code=400)
            return
        if pin != pin2:
            self._send(MSG_PAGE.replace(
                "%MSG%",
                "The two PINs did not match - nothing changed."),
                code=400)
            return
        set_pin(pin)
        self._redirect_home(with_cookie=True)

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/manifest.webmanifest":
            self._send(MANIFEST, "application/manifest+json")
            return
        if path == "/icon-192.png":
            self._send(ICON192, "image/png")
            return
        if path == "/icon-512.png":
            self._send(ICON512, "image/png")
            return
        if path == "/sw.js":
            self._send(SW, "text/javascript")
            return
        if path == "/list.txt":
            if not self._gate(api=True):
                return
            text = "\n".join(load_links())
            self._send(text + ("\n" if text else ""),
                       "text/plain; charset=utf-8")
            return
        if path == "/list.json":
            if not self._gate(api=True):
                return
            items = []
            speeds = load_speeds()
            for e in load_links():
                url, _, poster, category, size = split_entry(e)
                rec = speeds.get(url) or {}
                speed = None
                if rec.get("best"):
                    speed = {"best": rec["best"],
                             "need": rec.get("need"),
                             "verdict": rec.get("verdict")}
                items.append({"url": url, "title": display_title(e),
                              "poster": poster, "category": category,
                              "size": int(size) if size else None,
                              "speed": speed})
            self._json(items)
            return
        if not self._gate():
            return
        self._send(PAGE.replace("<!--PINSECTION-->",
                                pin_section_html()))

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        form = parse_qs(self.rfile.read(length).decode("utf-8"))
        path = self.path.split("?")[0]
        if path == "/unlock":
            self._unlock(form)
            return
        if path == "/setpin":
            self._setpin(form)
            return
        if not self._gate(api=True):
            return
        links = load_links()
        if path == "/add":
            url = (form.get("url") or [""])[0].strip()
            if not url.startswith("http"):
                self._json({"ok": False,
                            "error": "That does not look like a link"},
                           400)
                return
            for e in links:
                if split_entry(e)[0] == url:
                    self._json({"ok": False,
                                "error": "Already in your list"}, 409)
                    return
            title, size, error = verify(url)
            if error:
                self._json({"ok": False, "error": error}, 422)
                return
            poster = fetch_poster(title or display_title(url))
            category = clean_category((form.get("category") or [""])[0])
            links.append(join_entry(url, title, poster, category,
                                    str(size) if size else ""))
            save_links(links)
            speed = ""
            try:
                speed = speed_summary(speedtest(url))
            except Exception:
                speed = ""
            self._json({"ok": True,
                        "title": title or display_title(url),
                        "poster": poster, "category": category,
                        "size": size_text(size), "speed": speed})
            return
        if path == "/categorize":
            try:
                idx = int((form.get("index") or ["-1"])[0])
                category = clean_category(
                    (form.get("category") or [""])[0])
                if 0 <= idx < len(links):
                    url, title, poster, _, size = \
                        split_entry(links[idx])
                    links[idx] = join_entry(url, title, poster,
                                            category, size)
                    save_links(links)
            except ValueError:
                pass
            self._json({"ok": True})
            return
        if path == "/delete":
            try:
                idx = int((form.get("index") or ["-1"])[0])
                if 0 <= idx < len(links):
                    store_speed(split_entry(links[idx])[0], None)
                    del links[idx]
                    save_links(links)
            except ValueError:
                pass
            self._json({"ok": True})
            return
        if path == "/recheck":
            try:
                idx = int((form.get("index") or ["-1"])[0])
            except ValueError:
                idx = -1
            if not (0 <= idx < len(links)):
                self._json({"ok": False,
                            "error": "no such entry"}, 400)
                return
            url, otitle, poster, category, osize = \
                split_entry(links[idx])
            title, size, error = verify(url)
            if error:
                self._json({"ok": True, "alive": False,
                            "detail": error})
            else:
                if size and str(size) != osize:
                    links[idx] = join_entry(url, otitle, poster,
                                            category, str(size))
                    save_links(links)
                speed = ""
                try:
                    speed = speed_summary(speedtest(url))
                except Exception:
                    speed = ""
                self._json({"ok": True, "alive": True,
                            "detail": title or "Link is working",
                            "size": size_text(size),
                            "speed": speed})
            return
        self._json({"ok": False, "error": "unknown path"}, 404)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    threading.Thread(target=backfill_posters, daemon=True).start()
    threading.Thread(target=backfill_sizes, daemon=True).start()
    threading.Thread(target=backfill_speeds, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
