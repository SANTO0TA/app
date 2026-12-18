#!/usr/bin/env python3
import concurrent.futures
import json
import os
import re
import socket
import ssl
import time
import urllib.request

SOURCES = [
    s.strip()
    for s in os.environ.get("PROXY_SOURCES", "").splitlines()
    if s.strip()
] or [
    "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
    "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&country=DE&timeout=6000&ssl=yes",
]

HOST_PORT_RE = re.compile(r"^\d{1,3}(?:\.\d{1,3}){3}:\d{2,5}$")
MAX_CANDIDATES = 250
MAX_GOOD = 25


def fetch_candidates():
    seen = set()
    out = []
    for url in SOURCES:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "ProxyUpdater/1.0"})
            with urllib.request.urlopen(req, timeout=12) as resp:
                text = resp.read().decode("utf-8", "ignore")
            for line in text.splitlines():
                item = line.strip()
                if HOST_PORT_RE.match(item) and item not in seen:
                    seen.add(item)
                    out.append(item)
                    if len(out) >= MAX_CANDIDATES:
                        return out
        except Exception as e:
            print(f"[warn] source failed {url}: {e}")
    return out


def verify_proxy(entry):
    host, port_str = entry.split(":")
    port = int(port_str)
    t0 = time.monotonic()
    raw_sock = None
    tls_sock = None
    try:
        raw_sock = socket.create_connection((host, port), timeout=5)
        raw_sock.settimeout(5)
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
        tls_sock.settimeout(5)
        tls_sock.sendall(
            b"GET / HTTP/1.0\r\n"
            b"Host: api.country.is\r\n"
            b"User-Agent: ProxyUpdater/1.0\r\n"
            b"Connection: close\r\n\r\n"
        )
        data = b""
        while len(data) < 8192:
            chunk = tls_sock.recv(2048)
            if not chunk:
                break
            data += chunk
        body = data.split(b"\r\n\r\n", 1)[1].decode("utf-8", "ignore")
        obj = json.loads(body)
        if obj.get("country", "").upper() == "DE":
            ms = int((time.monotonic() - t0) * 1000)
            return (ms, entry)
    except Exception:
        return None
    finally:
        for s in (tls_sock, raw_sock):
            if s:
                try:
                    s.close()
                except Exception:
                    pass
    return None


def main():
    candidates = fetch_candidates()
    print(f"Fetched {len(candidates)} candidate proxies")
    good = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=15) as pool:
        futures = [pool.submit(verify_proxy, c) for c in candidates]
        for fut in concurrent.futures.as_completed(futures):
            res = fut.result()
            if res:
                good.append(res)
                print(f"[DE OK] {res[1]} ({res[0]}ms)")
                if len(good) >= MAX_GOOD:
                    break
    good.sort(key=lambda x: x[0])
    payload = {
        "updatedAt": int(time.time() * 1000),
        "count": len(good),
        "proxies": [entry for _, entry in good],
    }
    with open("de_proxies.json", "w", encoding="utf-8") as f:
        json.dump(payload, f, indent=2)
    print(f"Saved {len(good)} verified DE proxies to de_proxies.json")


if __name__ == "__main__":
    main()
