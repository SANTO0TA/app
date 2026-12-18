#!/usr/bin/env python3
"""Fetch public HTTP proxies, verify HTTPS CONNECT + real exit country,
and write proxies_by_country.json in the format expected by ProxyBrowser.
"""

from __future__ import annotations

import concurrent.futures
import datetime as dt
import ipaddress
import json
import os
import random
import re
import socket
import ssl
import sys
import time
import urllib.error
import urllib.request
from typing import Dict, List, Optional, Tuple

OUTPUT_PATH = "proxies_by_country.json"
MAX_CANDIDATES = 1600
MAX_PER_COUNTRY = 25
MAX_WORKERS = 80
SOCKET_TIMEOUT = 5.5
CONNECT_BUDGET = 9.0
FETCH_TIMEOUT = 15

# Public plain-text HTTP/HTTPS proxy feeds (failures are skipped gracefully).
PROXY_FEEDS: List[Tuple[str, bool]] = [
    # (url, is_de_priority)
    ("https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=7000&country=DE&ssl=yes&anonymity=all", True),
    ("https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=7000&country=all&ssl=yes&anonymity=all", False),
    ("https://raw.githubusercontent.com/TheSpeedX/SOCKS-List/master/http.txt", False),
    ("https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt", False),
    ("https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/protocols/http/data.txt", False),
    ("https://raw.githubusercontent.com/vakhov/fresh-proxy-list/master/http.txt", False),
    ("https://raw.githubusercontent.com/roosterkid/openproxylist/main/HTTPS_RAW.txt", False),
    ("https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt", False),
]

# HTTPS JSON endpoints returning exit IP + ISO 2-letter country code.
CHECK_ENDPOINTS: List[Tuple[str, str, str, str]] = [
    # (host, path, country_key, ip_key)
    ("api.country.is", "/", "country", "ip"),
    ("ipinfo.io", "/json", "country", "ip"),
    ("ipwho.is", "/", "country_code", "ip"),
]

PROXY_RE = re.compile(r"(?:https?://)?(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})\b")
USER_AGENT = "Mozilla/5.0 (compatible; ProxyUpdater/1.0)"
SSL_CTX = ssl.create_default_context()


def is_public_ipv4(ip_str: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip_str)
    except ValueError:
        return False
    return not (
        addr.is_private
        or addr.is_loopback
        or addr.is_link_local
        or addr.is_multicast
        or addr.is_reserved
        or addr.is_unspecified
    )


def extract_proxies(text: str) -> List[Tuple[str, int]]:
    found: List[Tuple[str, int]] = []
    for m in PROXY_RE.finditer(text):
        ip_str, port_str = m.group(1), m.group(2)
        try:
            port = int(port_str)
        except ValueError:
            continue
        if not (1 <= port <= 65535):
            continue
        if not is_public_ipv4(ip_str):
            continue
        found.append((ip_str, port))
    return found


def fetch_text(url: str, timeout: int = FETCH_TIMEOUT) -> str:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": USER_AGENT, "Accept": "text/plain, application/json"},
    )
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        raw = resp.read(5 * 1024 * 1024)
    return raw.decode("utf-8", errors="ignore")


def load_previous_countries(path: str) -> Dict[str, List[str]]:
    if not os.path.exists(path):
        return {}
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        countries = data.get("countries")
        if isinstance(countries, dict):
            return {
                str(k).upper(): [str(x) for x in v if isinstance(x, str)]
                for k, v in countries.items()
                if isinstance(v, list)
            }
    except Exception as exc:
        print(f"Warning: could not read previous {path}: {exc}", file=sys.stderr)
    return {}


def select_check_endpoint() -> Tuple[Tuple[str, str, str, str], Optional[str]]:
    for ep in CHECK_ENDPOINTS:
        host, path, country_key, ip_key = ep
        url = f"https://{host}{path}"
        try:
            data = json.loads(fetch_text(url, timeout=10))
            cc = str(data.get(country_key, "")).strip().upper()
            ip = str(data.get(ip_key, "")).strip()
            if len(cc) == 2 and cc.isalpha() and ip:
                print(f"Selected check endpoint: https://{host}{path} (runner country={cc})")
                return ep, ip
        except Exception as exc:
            print(f"Check endpoint {host} unavailable: {exc}", file=sys.stderr)
    print("Warning: all direct endpoint probes failed; defaulting to api.country.is", file=sys.stderr)
    return CHECK_ENDPOINTS[0], None


def decode_chunked(body: bytes) -> bytes:
    out = bytearray()
    pos = 0
    length = len(body)
    while pos < length:
        line_end = body.find(b"\r\n", pos)
        if line_end == -1:
            break
        size_token = body[pos:line_end].split(b";", 1)[0].strip()
        try:
            chunk_size = int(size_token, 16)
        except ValueError:
            break
        pos = line_end + 2
        if chunk_size == 0:
            break
        if pos + chunk_size > length:
            out.extend(body[pos:])
            break
        out.extend(body[pos : pos + chunk_size])
        pos += chunk_size + 2
    return bytes(out)


def parse_http_json_body(raw_response: bytes) -> Optional[dict]:
    sep = raw_response.find(b"\r\n\r\n")
    if sep == -1:
        return None
    header_bytes = raw_response[:sep]
    body = raw_response[sep + 4 :]
    header_lines = header_bytes.decode("latin-1", errors="ignore").split("\r\n")
    if not header_lines:
        return None
    status_line = header_lines[0].strip()
    parts = status_line.split()
    if len(parts) < 2 or not parts[0].upper().startswith("HTTP/") or parts[1] != "200":
        return None
    headers = {}
    for line in header_lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip().lower()
    if "chunked" in headers.get("transfer-encoding", ""):
        body = decode_chunked(body)
    text = body.decode("utf-8", errors="ignore").strip()
    if not text.startswith("{"):
        return None
    try:
        parsed = json.loads(text)
        return parsed if isinstance(parsed, dict) else None
    except json.JSONDecodeError:
        return None


def recv_until_headers(sock: socket.socket, deadline: float, max_bytes: int = 8192) -> bytes:
    buf = bytearray()
    while len(buf) < max_bytes:
        rem = deadline - time.monotonic()
        if rem <= 0:
            raise TimeoutError("deadline exceeded")
        sock.settimeout(min(SOCKET_TIMEOUT, rem))
        chunk = sock.recv(2048)
        if not chunk:
            break
        buf.extend(chunk)
        if b"\r\n\r\n" in buf:
            break
    return bytes(buf)


def recv_all(sock: socket.socket, deadline: float, max_bytes: int = 32768) -> bytes:
    buf = bytearray()
    while len(buf) < max_bytes:
        rem = deadline - time.monotonic()
        if rem <= 0:
            break
        sock.settimeout(min(SOCKET_TIMEOUT, rem))
        try:
            chunk = sock.recv(4096)
        except socket.timeout:
            break
        if not chunk:
            break
        buf.extend(chunk)
    return bytes(buf)


def verify_proxy(
    proxy: Tuple[str, int],
    endpoint: Tuple[str, str, str, str],
    runner_ip: Optional[str],
) -> Optional[Tuple[str, str, int]]:
    ip_str, port = proxy
    host, path, country_key, ip_key = endpoint
    start = time.monotonic()
    deadline = start + CONNECT_BUDGET
    raw_sock: Optional[socket.socket] = None
    tls_sock: Optional[ssl.SSLSocket] = None
    try:
        raw_sock = socket.create_connection((ip_str, port), timeout=SOCKET_TIMEOUT)
        raw_sock.settimeout(SOCKET_TIMEOUT)
        connect_req = (
            f"CONNECT {host}:443 HTTP/1.1\r\n"
            f"Host: {host}:443\r\n"
            "Proxy-Connection: keep-alive\r\n\r\n"
        ).encode("ascii")
        raw_sock.sendall(connect_req)

        hdr = recv_until_headers(raw_sock, deadline)
        first_line = hdr.split(b"\r\n", 1)[0].decode("latin-1", errors="ignore").strip()
        parts = first_line.split()
        if len(parts) < 2 or not parts[0].upper().startswith("HTTP/") or parts[1] != "200":
            return None

        rem = deadline - time.monotonic()
        if rem <= 0.2:
            return None
        raw_sock.settimeout(min(SOCKET_TIMEOUT, rem))
        tls_sock = SSL_CTX.wrap_socket(raw_sock, server_hostname=host)
        raw_sock = None

        http_req = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}\r\n"
            f"User-Agent: {USER_AGENT}\r\n"
            "Accept: application/json\r\n"
            "Connection: close\r\n\r\n"
        ).encode("ascii")
        tls_sock.sendall(http_req)

        response = recv_all(tls_sock, deadline)
        data = parse_http_json_body(response)
        if not data:
            return None

        cc = str(data.get(country_key, "")).strip().upper()
        exit_ip = str(data.get(ip_key, "")).strip()
        if len(cc) != 2 or not cc.isalpha() or not cc.isascii():
            return None
        if not exit_ip:
            return None
        if runner_ip and exit_ip == runner_ip:
            # Transparent proxy leaking the runner IP; skip.
            return None

        latency_ms = int((time.monotonic() - start) * 1000)
        return cc, f"http://{ip_str}:{port}", latency_ms
    except Exception:
        return None
    finally:
        for s in (tls_sock, raw_sock):
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass


def gather_candidates(prev_countries: Dict[str, List[str]]) -> List[Tuple[str, int]]:
    seen = set()
    priority: List[Tuple[str, int]] = []
    regular: List[Tuple[str, int]] = []

    # Re-verify previously working proxies first (DE first, then others)
    prev_de = prev_countries.get("DE", [])
    for item in prev_de:
        for p in extract_proxies(item):
            if p not in seen:
                seen.add(p)
                priority.append(p)
    for cc, items in prev_countries.items():
        if cc == "DE":
            continue
        for item in items:
            for p in extract_proxies(item):
                if p not in seen:
                    seen.add(p)
                    priority.append(p)

    # Fetch external public feeds
    for url, is_de_priority in PROXY_FEEDS:
        try:
            body = fetch_text(url)
            extracted = extract_proxies(body)
            print(f"Fetched {len(extracted)} entries from {url}")
            target = priority if is_de_priority else regular
            for p in extracted:
                if p not in seen:
                    seen.add(p)
                    target.append(p)
        except Exception as exc:
            print(f"Feed skipped ({url}): {exc}", file=sys.stderr)

    random.shuffle(regular)
    combined = priority + regular
    return combined[:MAX_CANDIDATES]


def main() -> int:
    prev_countries = load_previous_countries(OUTPUT_PATH)
    endpoint, runner_ip = select_check_endpoint()
    candidates = gather_candidates(prev_countries)
    print(f"Testing {len(candidates)} unique HTTP proxies for HTTPS CONNECT + country...")

    if not candidates:
        print("No candidates collected; keeping existing file if present.", file=sys.stderr)
        return 0

    by_country: Dict[str, List[Tuple[int, str]]] = {}
    tested = 0
    working = 0

    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as executor:
        futures = [executor.submit(verify_proxy, p, endpoint, runner_ip) for p in candidates]
        for fut in concurrent.futures.as_completed(futures):
            tested += 1
            res = fut.result()
            if res is None:
                continue
            cc, proxy_url, latency_ms = res
            working += 1
            by_country.setdefault(cc, []).append((latency_ms, proxy_url))

    print(f"Done: tested={tested}, working={working}, countries={len(by_country)}")

    if working == 0:
        print("Warning: 0 working proxies found; keeping existing file untouched.", file=sys.stderr)
        return 0

    countries_out: Dict[str, List[str]] = {}
    for cc in sorted(by_country.keys()):
        dedup: Dict[str, int] = {}
        for latency_ms, proxy_url in by_country[cc]:
            if proxy_url not in dedup or latency_ms < dedup[proxy_url]:
                dedup[proxy_url] = latency_ms
        ordered = sorted(dedup.items(), key=lambda kv: kv[1])[:MAX_PER_COUNTRY]
        countries_out[cc] = [url for url, _ in ordered]

    # Skip writing if verified proxy sets did not change and file already exists.
    if os.path.exists(OUTPUT_PATH) and prev_countries == countries_out:
        print("Proxy list unchanged; skipping file write.")
        return 0

    payload = {
        "updated_at": dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat(),
        "total_proxies": sum(len(v) for v in countries_out.values()),
        "total_countries": len(countries_out),
        "countries": countries_out,
    }
    tmp_path = f"{OUTPUT_PATH}.tmp"
    with open(tmp_path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
        f.write("\n")
    os.replace(tmp_path, OUTPUT_PATH)
    top_preview = ", ".join(f"{k}:{len(v)}" for k, v in list(countries_out.items())[:12])
    print(f"Wrote {OUTPUT_PATH} ({payload['total_proxies']} proxies across {payload['total_countries']} countries). Sample: {top_preview}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
