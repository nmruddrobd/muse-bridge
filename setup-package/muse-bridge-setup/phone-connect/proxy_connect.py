#!/usr/bin/env python3
"""ProxyCommand helper: CONNECT through the runtime HTTP proxy (env HTTPS_PROXY,
port replaced with 3130 for the Tailscale tunnel) to host:port given as argv."""
import base64
import os
import select
import socket
import sys
from urllib.parse import urlparse

def main():
    host, port = sys.argv[1], int(sys.argv[2])
    raw = os.environ["HTTPS_PROXY"]
    u = urlparse(raw)
    proxy_host = u.hostname
    proxy_port = 3130
    s = socket.create_connection((proxy_host, proxy_port), timeout=30)
    req = f"CONNECT {host}:{port} HTTP/1.1\r\nHost: {host}:{port}\r\n"
    if u.username:
        cred = f"{u.username}:{u.password or ''}".encode()
        req += "Proxy-Authorization: Basic " + base64.b64encode(cred).decode() + "\r\n"
    req += "\r\n"
    s.sendall(req.encode())
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = s.recv(4096)
        if not chunk:
            sys.stderr.write("proxy closed during CONNECT\n")
            return 1
        buf += chunk
    status = buf.split(b"\r\n", 1)[0]
    if b" 200 " not in status and not status.endswith(b" 200"):
        sys.stderr.write(f"CONNECT failed: {status!r}\n")
        return 1
    # any extra bytes after headers belong to the tunnel
    extra = buf.split(b"\r\n\r\n", 1)[1]
    if extra:
        os.write(1, extra)
    s.setblocking(False)
    stdin_fd = 0
    stdout_fd = 1
    while True:
        r, _, _ = select.select([s, stdin_fd], [], [], 60)
        if not r:
            return 0
        for fd in r:
            if fd is s:
                data = s.recv(65536)
                if not data:
                    return 0
                os.write(stdout_fd, data)
            else:
                data = os.read(stdin_fd, 65536)
                if not data:
                    try:
                        s.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass
                    return 0
                s.sendall(data)

if __name__ == "__main__":
    sys.exit(main())
