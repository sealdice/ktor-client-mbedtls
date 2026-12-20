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
        if self.path == "/upload":
            assert data == bytes(range(256)) * 512
            assert "Transfer-Encoding" not in self.headers
            self.send_response(204)
            self.end_headers()
            return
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

    def do_HEAD(self):
        self.send_response(200)
        self.send_header("Content-Length", "131072")
        self.end_headers()

    def do_GET(self):
        if self.path.startswith("http://"):
            assert self.path == "http://example.invalid:8123/file?a=1"
            assert self.headers.get("Host") == "example.invalid:8123"
            assert self.headers.get("Proxy-Authorization") == "Basic dXNlcjpwYXNz"
        else:
            assert "Proxy-Authorization" not in self.headers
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
        elif self.path.startswith("/id/"):
            self.send_response(200)
            data = self.path.split("/")[-1].encode()
        elif self.path.startswith("http://"):
            self.send_response(200)
            data = b"proxied"
        else:
            self.send_response(200)
            data = bytes(range(256)) * 512 if self.path == "/binary" else b"secure"
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_CONNECT(self):
        self.server.proxied = True
        assert self.path == "127.0.0.1:%s" % self.server.tls_port
        assert self.headers.get("Proxy-Authorization") == "Basic dXNlcjpwYXNz"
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


def tls_context(cert, key, ip):
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-addext", f"subjectAltName=IP:{ip}",
                    "-keyout", key, "-out", cert], check=True, stderr=subprocess.PIPE)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    return context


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
        context = tls_context(cert, key, "127.0.0.1")
        with server(context) as tls, server() as http, socket.socket() as stalled:
            # Accept TCP at the OS level but never send a TLS handshake.
            stalled.bind(("127.0.0.1", 0))
            stalled.listen()
            slow = f"https://127.0.0.1:{stalled.getsockname()[1]}/"
            http.proxied = False
            http.tls_port = tls.server_port
            secure = f"https://127.0.0.1:{tls.server_port}/"
            subprocess.run([*cmd, "untrusted", secure], check=True, timeout=35)
            subprocess.run([*cmd, "explicit", secure, str(cert)], check=True, timeout=35)
            shutil.copy(cert, temp / "cacert.pem")
            subprocess.run([*cmd, "http", f"http://127.0.0.1:{http.server_port}", secure, slow],
                           check=True, timeout=45)
            assert http.proxied
        # Trust the certificate but require the peer to match the requested host.
        with server(tls_context(temp / "cacert.pem", key, "127.0.0.2")) as tls:
            subprocess.run([*cmd, "untrusted", f"https://127.0.0.1:{tls.server_port}/"],
                           check=True, timeout=35)


if __name__ == "__main__":
    main()
