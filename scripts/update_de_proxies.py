#!/usr/bin/env python3
import concurrent.futures, json, os, re, socket, ssl, time, urllib.request
from collections import defaultdict

SOURCES = [
    s.strip() for s in os.environ.get("PROXY_SOURCES", "").splitlines() if s.strip()
] or [
    "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
    "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
    "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=6000&ssl=yes",
]

HOST_PORT_RE = re.compile(r"^\d{1,3}(?:\.\d{1,3}){3}:\d{2,5}$")
MAX_CANDIDATES = 400
MAX_PER_COUNTRY = 20

def fetch_candidates():
    seen, out = set(), []
    for url in SOURCES:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "ProxyUpdater/2.0"})
            with urllib.request.urlopen(req, timeout=15) as resp:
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
    raw_sock = tls_sock = None
    try:
        raw_sock = socket.create_connection((host, port), timeout=5)
        raw_sock.settimeout(5)
        raw_sock.sendall(b"CONNECT api.country.is:443 HTTP/1.1\r\nHost: api.country.is:443\r\nConnection: close\r\n\r\n")
        head = b""
        while b"\r\n\r\n" not in head and len(head) < 4096:
            chunk = raw_sock.recv(1024)
            if not chunk: return None
            head += chunk
        parts = head.split(b"\r\n", 1)[0].decode("latin1", "ignore").split(" ")
        if len(parts) < 2 or parts[1] != "200": return None
        ctx = ssl.create_default_context()
        tls_sock = ctx.wrap_socket(raw_sock, server_hostname="api.country.is")
        tls_sock.settimeout(5)
        tls_sock.sendall(b"GET / HTTP/1.0\r\nHost: api.country.is\r\nUser-Agent: ProxyUpdater/2.0\r\nConnection: close\r\n\r\n")
        data = b""
        while len(data) < 8192:
            chunk = tls_sock.recv(2048)
            if not chunk: break
            data += chunk
        obj = json.loads(data.split(b"\r\n\r\n", 1)[1].decode("utf-8", "ignore"))
        cc = obj.get("country", "").upper().strip()
        if len(cc) == 2 and cc.isalpha():
            return (cc, int((time.monotonic() - t0) * 1000), entry)
    except Exception:
        return None
    finally:
        for s in (tls_sock, raw_sock):
            if s:
                try: s.close()
                except Exception: pass
    return None

def main():
    candidates = fetch_candidates()
    print(f"Fetched {len(candidates)} candidate proxies")
    by_country = defaultdict(list)
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
        for fut in concurrent.futures.as_completed([pool.submit(verify_proxy, c) for c in candidates]):
            res = fut.result()
            if res:
                cc, ms, entry = res
                if len(by_country[cc]) < MAX_PER_COUNTRY:
                    by_country[cc].append((ms, entry))
                    print(f"[{cc} OK] {entry} ({ms}ms)")
    countries_out = {cc: [e for _, e in sorted(by_country[cc], key=lambda x: x[0])] for cc in sorted(by_country)}
    now_ms = int(time.time() * 1000)
    with open("proxies_by_country.json", "w", encoding="utf-8") as f:
        json.dump({"updatedAt": now_ms, "countryCount": len(countries_out), "countries": countries_out}, f, indent=2)
    de_list = countries_out.get("DE", [])
    with open("de_proxies.json", "w", encoding="utf-8") as f:
        json.dump({"updatedAt": now_ms, "count": len(de_list), "proxies": de_list}, f, indent=2)
    print(f"Saved {len(countries_out)} countries ({len(de_list)} DE)")

if __name__ == "__main__":
    main()
