#!/usr/bin/env python3
import concurrent.futures
import ipaddress
import json
import os
import random
import re
import socket
import ssl
import struct
import time
import urllib.request
from collections import defaultdict

# (protocol, url)
DEFAULT_SOURCES = [
    # --- HTTP / HTTPS sources ---
    ("http", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt"),
    ("http", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt"),
    ("http", "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=6000&ssl=yes"),
    ("http", "https://api.proxyscrape.com/v3/free-proxy-list/get?request=displayproxies&protocol=http&proxy_format=ipport&format=text&timeout=8000"),
    ("http", "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt"),
    ("http", "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/http.txt"),
    ("http", "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/https.txt"),
    ("http", "https://raw.githubusercontent.com/MuRongPIG/Proxy-Master/main/http.txt"),
    ("http", "https://raw.githubusercontent.com/roosterkid/openproxylist/main/HTTPS_RAW.txt"),
    ("http", "https://raw.githubusercontent.com/officialputuid/KangProxy/KangProxy/http/http.txt"),
    ("http", "https://raw.githubusercontent.com/officialputuid/KangProxy/KangProxy/https/https.txt"),
    ("http", "https://raw.githubusercontent.com/prxchk/proxy-list/main/http.txt"),
    ("http", "https://raw.githubusercontent.com/vakhov/fresh-proxy-list/master/http.txt"),
    ("http", "https://raw.githubusercontent.com/vakhov/fresh-proxy-list/master/https.txt"),
    ("http", "https://raw.githubusercontent.com/ErcinDedeoglu/proxies/main/proxies/http.txt"),
    ("http", "https://raw.githubusercontent.com/ErcinDedeoglu/proxies/main/proxies/https.txt"),
    ("http", "https://raw.githubusercontent.com/mmpx12/proxy-list/master/https.txt"),
    ("http", "https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/protocols/http/data.txt"),
    ("http", "https://raw.githubusercontent.com/sunny9577/proxy-scraper/master/proxies.txt"),
    ("http", "https://raw.githubusercontent.com/Zaeem20/FREE_PROXIES_LIST/master/http.txt"),
    ("http", "https://raw.githubusercontent.com/Zaeem20/FREE_PROXIES_LIST/master/https.txt"),
    ("http", "https://raw.githubusercontent.com/mertguvencli/http-proxy-list/main/proxy-list/data.txt"),
    ("http", "https://raw.githubusercontent.com/Anonym0usWork1221/Free-Proxies/main/proxy_files/http_proxies.txt"),
    ("http", "https://raw.githubusercontent.com/Anonym0usWork1221/Free-Proxies/main/proxy_files/https_proxies.txt"),

    # --- SOCKS5 sources (used when ENABLE_SOCKS5=1) ---
    ("socks5", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt"),
    ("socks5", "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=6000"),
    ("socks5", "https://api.proxyscrape.com/v3/free-proxy-list/get?request=displayproxies&protocol=socks5&proxy_format=ipport&format=text&timeout=8000"),
    ("socks5", "https://raw.githubusercontent.com/MuRongPIG/Proxy-Master/main/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/roosterkid/openproxylist/main/SOCKS5_RAW.txt"),
    ("socks5", "https://raw.githubusercontent.com/officialputuid/KangProxy/KangProxy/socks5/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/prxchk/proxy-list/main/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/vakhov/fresh-proxy-list/master/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/ErcinDedeoglu/proxies/main/proxies/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/protocols/socks5/data.txt"),
    ("socks5", "https://raw.githubusercontent.com/Zaeem20/FREE_PROXIES_LIST/master/socks5.txt"),
    ("socks5", "https://raw.githubusercontent.com/Anonym0usWork1221/Free-Proxies/main/proxy_files/socks5_proxies.txt"),

    # --- JSON API source (Geonode) ---
    ("geonode", "https://proxylist.geonode.com/api/proxy-list?limit=500&page=1&sort_by=lastChecked&sort_type=desc"),
]

ENABLE_SOCKS5 = os.environ.get("ENABLE_SOCKS5", "1").strip() not in ("0", "false", "False", "no")


def parse_env_sources():
    raw = os.environ.get("PROXY_SOURCES", "").strip()
    if not raw:
        return [s for s in DEFAULT_SOURCES if ENABLE_SOCKS5 or s[0] != "socks5"]
    parsed = []
    for line in raw.splitlines():
        s = line.strip()
        if not s:
            continue
        if "|" in s:
            proto, url = s.split("|", 1)
            proto = proto.strip().lower()
            if proto not in ("http", "socks5", "geonode"):
                proto = "http"
            if proto == "socks5" and not ENABLE_SOCKS5:
                continue
            parsed.append((proto, url.strip()))
        else:
            parsed.append(("http", s))
    return parsed or [s for s in DEFAULT_SOURCES if ENABLE_SOCKS5 or s[0] != "socks5"]


SOURCES = parse_env_sources()

HOST_PORT_SEARCH_RE = re.compile(r"(?:(https?|socks5h?)://)?(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})", re.IGNORECASE)
MAX_CANDIDATES = int(os.environ.get("MAX_CANDIDATES", "1500"))
MAX_PER_COUNTRY = int(os.environ.get("MAX_PER_COUNTRY", "30"))
MAX_WORKERS = int(os.environ.get("PROXY_WORKERS", "60"))
FETCH_WORKERS = int(os.environ.get("FETCH_WORKERS", "12"))
PER_SOURCE_CAP = int(os.environ.get("PER_SOURCE_CAP", "800"))
CONNECT_TIMEOUT = 4.0
TLS_TIMEOUT = 4.5

SSL_CTX = ssl.create_default_context()


def is_valid_public_ipv4_port(ip_str, port_str):
    try:
        port = int(port_str)
        if not (1 <= port <= 65535):
            return False
        addr = ipaddress.IPv4Address(ip_str)
        return addr.is_global
    except Exception:
        return False


def parse_proxy_entry(default_proto, line):
    m = HOST_PORT_SEARCH_RE.search(line.strip())
    if not m:
        return None
    scheme = (m.group(1) or "").lower()
    ip_str, port_str = m.group(2), m.group(3)
    if not is_valid_public_ipv4_port(ip_str, port_str):
        return None
    if scheme.startswith("socks5"):
        if not ENABLE_SOCKS5:
            return None
        proto = "socks5"
    elif scheme.startswith("http"):
        proto = "http"
    else:
        proto = "socks5" if (default_proto == "socks5" and ENABLE_SOCKS5) else "http"
    return (proto, f"{ip_str}:{int(port_str)}")


def fetch_source_list(source):
    kind, url = source
    req = urllib.request.Request(url, headers={"User-Agent": "ProxyUpdater/4.0"})
    with urllib.request.urlopen(req, timeout=12) as resp:
        text = resp.read().decode("utf-8", "ignore")

    entries = []
    seen_local = set()

    if kind == "geonode":
        obj = json.loads(text)
        rows = obj.get("data", []) if isinstance(obj, dict) else []
        for row in rows:
            if not isinstance(row, dict):
                continue
            ip_str = str(row.get("ip", "")).strip()
            port_str = str(row.get("port", "")).strip()
            if not is_valid_public_ipv4_port(ip_str, port_str):
                continue
            protocols = [str(p).lower() for p in (row.get("protocols") or [])]
            if ENABLE_SOCKS5 and "socks5" in protocols:
                item = ("socks5", f"{ip_str}:{int(port_str)}")
            elif "https" in protocols or "http" in protocols:
                item = ("http", f"{ip_str}:{int(port_str)}")
            else:
                continue
            if item not in seen_local:
                seen_local.add(item)
                entries.append(item)
    else:
        for line in text.splitlines():
            item = parse_proxy_entry(kind, line)
            if item and item not in seen_local:
                seen_local.add(item)
                entries.append(item)

    random.shuffle(entries)
    if len(entries) > PER_SOURCE_CAP:
        entries = entries[:PER_SOURCE_CAP]
    return entries


def fetch_candidates():
    source_lists = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        fut_map = {pool.submit(fetch_source_list, src): src for src in SOURCES}
        for fut in concurrent.futures.as_completed(fut_map):
            kind, url = fut_map[fut]
            try:
                entries = fut.result()
                print(f"[source:{kind}] {url} -> {len(entries)} candidates")
                if entries:
                    source_lists.append(entries)
            except Exception as e:
                print(f"[warn:{kind}] skipped {url}: {e}")

    if not source_lists:
        return []

    random.shuffle(source_lists)
    seen = set()
    out = []
    indices = [0] * len(source_lists)
    while len(out) < MAX_CANDIDATES:
        progressed = False
        for i, entries in enumerate(source_lists):
            while indices[i] < len(entries):
                item = entries[indices[i]]
                indices[i] += 1
                if item not in seen:
                    seen.add(item)
                    out.append(item)
                    progressed = True
                    break
            if len(out) >= MAX_CANDIDATES:
                break
        if not progressed:
            break
    return out


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def open_tunnel(proto, host, port, target_host, target_port):
    raw_sock = socket.create_connection((host, port), timeout=CONNECT_TIMEOUT)
    raw_sock.settimeout(CONNECT_TIMEOUT)
    try:
        if proto == "socks5":
            raw_sock.sendall(b"\x05\x01\x00")
            choice = recv_exact(raw_sock, 2)
            if choice != b"\x05\x00":
                raw_sock.close()
                return None
            host_b = target_host.encode("utf-8")
            req = b"\x05\x01\x00\x03" + bytes([len(host_b)]) + host_b + struct.pack("!H", target_port)
            raw_sock.sendall(req)
            rep = recv_exact(raw_sock, 4)
            if not rep or rep[0] != 0x05 or rep[1] != 0x00:
                raw_sock.close()
                return None
            atyp = rep[3]
            if atyp == 0x01:
                if recv_exact(raw_sock, 4) is None:
                    raw_sock.close()
                    return None
            elif atyp == 0x04:
                if recv_exact(raw_sock, 16) is None:
                    raw_sock.close()
                    return None
            elif atyp == 0x03:
                ln_b = recv_exact(raw_sock, 1)
                if not ln_b or recv_exact(raw_sock, ln_b[0]) is None:
                    raw_sock.close()
                    return None
            else:
                raw_sock.close()
                return None
            if recv_exact(raw_sock, 2) is None:
                raw_sock.close()
                return None
            return raw_sock
        else:
            req = (
                f"CONNECT {target_host}:{target_port} HTTP/1.1\r\n"
                f"Host: {target_host}:{target_port}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("latin1")
            raw_sock.sendall(req)
            head = b""
            while b"\r\n\r\n" not in head and len(head) < 4096:
                chunk = raw_sock.recv(1024)
                if not chunk:
                    raw_sock.close()
                    return None
                head += chunk
            status_line = head.split(b"\r\n", 1)[0].decode("latin1", "ignore")
            parts = status_line.split(" ")
            if len(parts) < 2 or parts[1] != "200":
                raw_sock.close()
                return None
            return raw_sock
    except Exception:
        try:
            raw_sock.close()
        except Exception:
            pass
        return None


def is_valid_cc(value):
    cc = str(value or "").upper().strip()
    return cc if len(cc) == 2 and cc.isascii() and cc.isalpha() else None


def tls_get(raw_sock, target_host, path):
    tls_sock = None
    try:
        tls_sock = SSL_CTX.wrap_socket(raw_sock, server_hostname=target_host)
        tls_sock.settimeout(TLS_TIMEOUT)
        req = (
            f"GET {path} HTTP/1.0\r\n"
            f"Host: {target_host}\r\n"
            f"User-Agent: ProxyUpdater/4.0\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("latin1")
        tls_sock.sendall(req)
        data = b""
        while len(data) < 8192:
            chunk = tls_sock.recv(2048)
            if not chunk:
                break
            data += chunk
        if b"\r\n\r\n" not in data:
            return (0, "")
        head, body = data.split(b"\r\n\r\n", 1)
        status_line = head.split(b"\r\n", 1)[0].decode("latin1", "ignore")
        parts = status_line.split(" ")
        status = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else 0
        return (status, body.decode("utf-8", "ignore").strip())
    finally:
        if tls_sock is not None:
            try:
                tls_sock.close()
            except Exception:
                pass
        else:
            try:
                raw_sock.close()
            except Exception:
                pass


def probe_country(proto, host, port):
    raw = None
    need_fallback = False
    try:
        raw = open_tunnel(proto, host, port, "api.country.is", 443)
        if raw is None:
            return None
        status, body = tls_get(raw, "api.country.is", "/")
        raw = None
        if status == 200 and body:
            obj = json.loads(body)
            cc = is_valid_cc(obj.get("country"))
            if cc:
                return cc
            need_fallback = True
        elif status in (403, 429, 500, 502, 503, 504) or status == 0:
            need_fallback = True
    except json.JSONDecodeError:
        need_fallback = True
    except Exception:
        if raw is not None:
            try:
                raw.close()
            except Exception:
                pass
        return None

    if not need_fallback:
        return None

    raw2 = None
    try:
        raw2 = open_tunnel(proto, host, port, "ipinfo.io", 443)
        if raw2 is None:
            return None
        status, body = tls_get(raw2, "ipinfo.io", "/country")
        raw2 = None
        if status == 200 and body:
            return is_valid_cc(body.splitlines()[0])
    except Exception:
        if raw2 is not None:
            try:
                raw2.close()
            except Exception:
                pass
    return None


def verify_proxy(candidate):
    proto, entry = candidate
    host, port_str = entry.split(":", 1)
    port = int(port_str)
    t0 = time.monotonic()
    cc = probe_country(proto, host, port)
    if not cc:
        return None
    ms = int((time.monotonic() - t0) * 1000)
    formatted = f"socks5://{entry}" if proto == "socks5" else entry
    return (cc, proto, ms, formatted)


def write_json_atomic(path, payload):
    tmp = f"{path}.tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(payload, f, indent=2)
    os.replace(tmp, path)


def main():
    candidates = fetch_candidates()
    http_c = sum(1 for p, _ in candidates if p == "http")
    s5_c = sum(1 for p, _ in candidates if p == "socks5")
    print(f"Testing {len(candidates)} balanced candidates (http={http_c}, socks5={s5_c}, socks5_enabled={ENABLE_SOCKS5}, workers={MAX_WORKERS})...")
    if not candidates:
        print("[warn] No candidates fetched; keeping existing proxy files.")
        return

    by_country = defaultdict(list)
    http_ok = 0
    s5_ok = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as pool:
        futures = [pool.submit(verify_proxy, c) for c in candidates]
        for fut in concurrent.futures.as_completed(futures):
            res = fut.result()
            if not res:
                continue
            cc, proto, ms, formatted = res
            if proto == "socks5":
                s5_ok += 1
            else:
                http_ok += 1
            by_country[cc].append((ms, formatted))
            print(f"[{cc} {proto.upper()} OK] {formatted} ({ms}ms)")

    countries_out = {
        cc: [entry for _, entry in sorted(items, key=lambda x: x[0])[:MAX_PER_COUNTRY]]
        for cc, items in sorted(by_country.items())
    }

    if not countries_out and os.path.exists("proxies_by_country.json"):
        print("[warn] 0 working proxies verified this run; preserving existing proxies_by_country.json.")
        return

    now_ms = int(time.time() * 1000)
    total_proxies = sum(len(v) for v in countries_out.values())
    write_json_atomic(
        "proxies_by_country.json",
        {
            "updatedAt": now_ms,
            "countryCount": len(countries_out),
            "totalProxies": total_proxies,
            "httpVerified": http_ok,
            "socks5Verified": s5_ok,
            "countries": countries_out,
        },
    )

    de_list = countries_out.get("DE", [])
    if de_list or not os.path.exists("de_proxies.json"):
        write_json_atomic(
            "de_proxies.json",
            {
                "updatedAt": now_ms,
                "count": len(de_list),
                "proxies": de_list,
            },
        )

    print(
        f"Saved {len(countries_out)} countries ({total_proxies} total stored, "
        f"http_ok={http_ok}, socks5_ok={s5_ok}, DE={len(de_list)})."
    )


if __name__ == "__main__":
    main()
