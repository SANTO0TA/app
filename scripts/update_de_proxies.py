#!/usr/bin/env python3
import concurrent.futures
import json
import os
import random
import re
import socket
import ssl
import time
import urllib.request
from collections import defaultdict

DEFAULT_SOURCES = [
    "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
    "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=6000&ssl=yes",
]

SOURCES = [
    s.strip() for s in os.environ.get("PROXY_SOURCES", "").splitlines() if s.strip()
] or DEFAULT_SOURCES

HOST_PORT_RE = re.compile(r"^(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})$")
MAX_CANDIDATES = int(os.environ.get("MAX_CANDIDATES", "900"))
MAX_PER_COUNTRY = int(os.environ.get("MAX_PER_COUNTRY", "20"))
MAX_WORKERS = int(os.environ.get("PROXY_WORKERS", "30"))
CONNECT_TIMEOUT = 4.0
TLS_TIMEOUT = 4.0


def is_valid_entry(item):
    m = HOST_PORT_RE.match(item)
    if not m:
        return False
    ip, port_str = m.group(1), m.group(2)
    port = int(port_str)
    if not (1 <= port <= 65535):
        return False
    parts = ip.split(".")
    return all(0 <= int(p) <= 255 for p in parts)


def fetch_source_list(url):
    req = urllib.request.Request(url, headers={"User-Agent": "ProxyUpdater/3.0"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        text = resp.read().decode("utf-8", "ignore")
    entries = []
    seen_local = set()
    for line in text.splitlines():
        item = line.strip()
        if is_valid_entry(item) and item not in seen_local:
            seen_local.add(item)
            entries.append(item)
    random.shuffle(entries)
    return entries


def fetch_candidates():
    source_lists = []
    for url in SOURCES:
        try:
            entries = fetch_source_list(url)
            print(f"[source] {url} -> {len(entries)} valid candidates")
            if entries:
                source_lists.append(entries)
        except Exception as e:
            print(f"[warn] source failed {url}: {e}")

    if not source_lists:
        return []

    # Round-robin across all sources so no single list crowds out the others.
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


def verify_proxy(entry):
    host, port_str = entry.split(":", 1)
    port = int(port_str)
    t0 = time.monotonic()
    raw_sock = None
    tls_sock = None
    try:
        raw_sock = socket.create_connection((host, port), timeout=CONNECT_TIMEOUT)
        raw_sock.settimeout(CONNECT_TIMEOUT)
        raw_sock.sendall(
            b"CONNECT api.country.is:443 HTTP/1.1\r\n"
            b"Host: api.country.is:443\r\n"
            b"Connection: close\r\n\r\n"
        )
        head = b""
        while b"\r\n\r\n" not in head and len(head) < 4096:
            chunk = raw_sock.recv(1024)
            if not chunk:
                return None
            head += chunk
        status_line = head.split(b"\r\n", 1)[0].decode("latin1", "ignore")
        parts = status_line.split(" ")
        if len(parts) < 2 or parts[1] != "200":
            return None

        ctx = ssl.create_default_context()
        tls_sock = ctx.wrap_socket(raw_sock, server_hostname="api.country.is")
        tls_sock.settimeout(TLS_TIMEOUT)
        tls_sock.sendall(
            b"GET / HTTP/1.0\r\n"
            b"Host: api.country.is\r\n"
            b"User-Agent: ProxyUpdater/3.0\r\n"
            b"Connection: close\r\n\r\n"
        )
        data = b""
        while len(data) < 8192:
            chunk = tls_sock.recv(2048)
            if not chunk:
                break
            data += chunk
        if b"\r\n\r\n" not in data:
            return None
        body = data.split(b"\r\n\r\n", 1)[1].decode("utf-8", "ignore").strip()
        obj = json.loads(body)
        cc = str(obj.get("country", "")).upper().strip()
        if len(cc) == 2 and cc.isascii() and cc.isalpha():
            ms = int((time.monotonic() - t0) * 1000)
            return (cc, ms, entry)
    except Exception:
        return None
    finally:
        for sock in (tls_sock, raw_sock):
            if sock is not None:
                try:
                    sock.close()
                except Exception:
                    pass
    return None


def write_json_atomic(path, payload):
    tmp = f"{path}.tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(payload, f, indent=2)
    os.replace(tmp, path)


def main():
    candidates = fetch_candidates()
    print(f"Testing {len(candidates)} balanced candidate proxies (workers={MAX_WORKERS})...")
    if not candidates:
        print("[warn] No candidates fetched; keeping existing proxy files.")
        return

    by_country = defaultdict(list)
    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as pool:
        futures = [pool.submit(verify_proxy, c) for c in candidates]
        for fut in concurrent.futures.as_completed(futures):
            res = fut.result()
            if not res:
                continue
            cc, ms, entry = res
            by_country[cc].append((ms, entry))
            print(f"[{cc} OK] {entry} ({ms}ms)")

    # Keep the fastest MAX_PER_COUNTRY entries per country.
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

    print(f"Saved {len(countries_out)} countries ({total_proxies} total proxies, {len(de_list)} DE).")


if __name__ == "__main__":
    main()
