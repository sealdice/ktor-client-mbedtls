"""Run the ARM64 smoke binary on a local Android runtime (or via a QEMU user-mode wrapper)."""
import argparse
import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import select
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):
        data = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path == "/refresh":
            assert data == b""
            self.send_response(204)
            self.end_headers()
            return
        assert self.path == "/sign?seq=123"
        assert self.headers.get_all("Authorization") == ["Bearer test-only"]
        assert self.headers.get_all("Content-Type") == ["application/json"]
        self.wfile.write(b"HTTP/1.1 100 Continue\r\n\r\n")
        self.send_response(200)
        self.send_header("X-Set-Token", "next")
        self.send_header("X-Multi", "a")
        self.send_header("X-Multi", "b")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()
        for chunk in (data[:8], data[8:]):
            self.wfile.write(b"%x\r\n" % len(chunk) + chunk + b"\r\n")
        self.wfile.write(b"0\r\n\r\n")

    def do_GET(self):
        if self.path == "/stall":
            time.sleep(2)
            self.close_connection = True
            return
        if self.path == "/truncated":
            self.wfile.write(b"HTTP/1.1 200 OK\r\nContent-Length: 12\r\n\r\nshort")
            self.close_connection = True
            return
        if self.path == "/redirect":
            self.send_response(302)
            self.send_header("Location", "/binary")
            data = b""
        else:
            self.send_response(200)
            data = bytes(range(256)) * 512 if self.path == "/binary" else b"secure"
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_CONNECT(self):
        self.server.proxied = True
        assert self.path == "127.0.0.1:%s" % self.server.tls_port
        with socket.create_connection(("127.0.0.1", self.server.tls_port), timeout=10) as upstream:
            self.wfile.write(b"HTTP/1.1 200 OK\r\n\r\n")
            while True:
                ready, _, _ = select.select([self.connection, upstream], [], [], 10)
                if not ready:
                    return
                for source in ready:
                    chunk = source.recv(16384)
                    if not chunk:
                        return
                    (upstream if source == self.connection else self.connection).sendall(chunk)


@contextlib.contextmanager
def server(context=None):
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as httpd:
        if context:
            httpd.socket = context.wrap_socket(httpd.socket, server_side=True)
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            yield httpd
        finally:
            httpd.shutdown()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=Path)
    parser.add_argument("--runner", help="Optional executable wrapper taking an absolute path and args")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(dir=args.binary.parent.resolve()) as tmp:
        temp = Path(tmp)
        exe = shutil.copy2(args.binary, temp / "smoke")
        cmd = ([args.runner] if args.runner else []) + [str(exe)]
        cert, key = temp / "cert.pem", temp / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                        "-keyout", key, "-out", cert], check=True, stderr=subprocess.PIPE)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        with server(context) as tls, server() as http:
            http.proxied = False
            http.tls_port = tls.server_port
            secure = f"https://127.0.0.1:{tls.server_port}/"
            subprocess.run([*cmd, "untrusted", secure], check=True, timeout=35)
            shutil.copy(cert, temp / "cacert.pem")
            subprocess.run([*cmd, "http", f"http://127.0.0.1:{http.server_port}", secure],
                           check=True, timeout=45)
            assert http.proxied


if __name__ == "__main__":
    main()
