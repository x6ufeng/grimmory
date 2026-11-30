"""
kobo-fetcher: a tiny HTTP sidecar that fetches kobo.com pages for Grimmory's
Kobo metadata provider.

Why: kobo.com sits behind Cloudflare bot management, which answers plain
Java/curl/OpenSSL TLS clients with a 403 "Challenged" page. curl_cffi can
present a real browser TLS/HTTP2 fingerprint (Safari passes, as of 2026-11).

Only https://www.kobo.com/ and https://kobo.com/ URLs are allowed (no open proxy).

Env:
  KOBO_FETCHER_PORT      listen port (default 8191)
  KOBO_PROXY             optional upstream proxy, e.g. http://192.168.1.2:7890 or socks5h://...
                         (falls back to HTTPS_PROXY / ALL_PROXY if unset)
  KOBO_IMPERSONATE       comma separated curl_cffi targets to try in order
                         (default "safari,safari_ios,safari17_0")
  KOBO_MIN_INTERVAL      minimum seconds between upstream requests (default 1.0)
  KOBO_CACHE_TTL         seconds to cache successful responses (default 900)
  KOBO_TIMEOUT           upstream timeout seconds (default 25)
"""
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from curl_cffi import requests as cr

PORT = int(os.environ.get("KOBO_FETCHER_PORT", "8191"))
PROXY = (os.environ.get("KOBO_PROXY") or os.environ.get("HTTPS_PROXY")
         or os.environ.get("https_proxy") or os.environ.get("ALL_PROXY") or "").strip() or None
TARGETS = [t.strip() for t in os.environ.get("KOBO_IMPERSONATE", "safari,safari_ios,safari17_0").split(",") if t.strip()]
MIN_INTERVAL = float(os.environ.get("KOBO_MIN_INTERVAL", "1.0"))
CACHE_TTL = float(os.environ.get("KOBO_CACHE_TTL", "900"))
TIMEOUT = float(os.environ.get("KOBO_TIMEOUT", "25"))
ALLOWED_HOSTS = {"www.kobo.com", "kobo.com"}

_lock = threading.Lock()
_last = [0.0]
_cache = {}
_sessions = {}


def _session(target):
    s = _sessions.get(target)
    if s is None:
        s = cr.Session(impersonate=target, proxies={"http": PROXY, "https": PROXY} if PROXY else None)
        _sessions[target] = s
    return s


def _is_challenge(status, text):
    return status in (403, 429, 503) and ("Challenged" in text[:5000] or "challenge-platform" in text or "cf-chl" in text)


def fetch(url, lang=None):
    key = (url, lang)
    now = time.time()
    hit = _cache.get(key)
    if hit and now - hit[0] < CACHE_TTL:
        return hit[1]
    headers = {}
    if lang:
        headers["Accept-Language"] = lang
    result = None
    with _lock:  # serialize upstream calls + polite pacing
        for target in TARGETS:
            wait = MIN_INTERVAL - (time.time() - _last[0])
            if wait > 0:
                time.sleep(wait)
            _last[0] = time.time()
            try:
                r = _session(target).get(url, headers=headers, timeout=TIMEOUT, allow_redirects=True)
            except Exception as e:  # network error, try the next fingerprint
                result = (502, url, "upstream error: %s" % e, target)
                continue
            text = r.text
            result = (r.status_code, str(r.url), text, target)
            if not _is_challenge(r.status_code, text):
                break
            _sessions.pop(target, None)  # drop cookies of a challenged session
    if result and result[0] == 200:
        _cache[key] = (time.time(), result)
        if len(_cache) > 500:
            for k in sorted(_cache, key=lambda k: _cache[k][0])[:100]:
                _cache.pop(k, None)
    return result


class Handler(BaseHTTPRequestHandler):
    server_version = "kobo-fetcher/1.0"

    def log_message(self, fmt, *args):
        print("%s - %s" % (self.address_string(), fmt % args), flush=True)

    def _send(self, status, body, ctype="text/plain; charset=utf-8", extra=None):
        data = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        u = urlparse(self.path)
        if u.path == "/health":
            return self._send(200, json.dumps({"ok": True, "proxy": bool(PROXY), "targets": TARGETS}), "application/json")
        if u.path != "/fetch":
            return self._send(404, "not found")
        qs = parse_qs(u.query)
        target = (qs.get("url") or [""])[0]
        lang = (qs.get("lang") or [None])[0]
        t = urlparse(target)
        if t.scheme != "https" or (t.hostname or "").lower() not in ALLOWED_HOSTS:
            return self._send(400, "only https://www.kobo.com URLs are allowed")
        status, final_url, text, used = fetch(target, lang)
        challenged = _is_challenge(status, text)
        self._send(status, text, "text/html; charset=utf-8",
                   {"X-Final-Url": final_url, "X-Impersonate": used, "X-Kobo-Challenged": "1" if challenged else "0"})


if __name__ == "__main__":
    print("kobo-fetcher listening on :%d proxy=%s targets=%s" % (PORT, "yes" if PROXY else "no", TARGETS), flush=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
