#!/usr/bin/env python3
"""Run the web remote locally, with no CORS needed: works with any firmware, 1.3.0 not required.

  python3 tools/web_remote.py            # then open http://127.0.0.1:8000/remote/

Serves site/ on 127.0.0.1 and forwards /camera/<ip>/api/state and /camera/<ip>/api/command to the
camera, so the page and the API share one origin. Only private IPv4 cameras and those two paths are
forwarded; the token passes through in the Authorization header and is never logged.
"""
import argparse
import http.client
import ipaddress
import re
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

SITE = Path(__file__).resolve().parent.parent / "site"
ROUTE = re.compile(r"^/camera/(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5}))?(/api/(?:state|command))$")


class Handler(SimpleHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/camera/"):
            return self.forward()
        return super().do_GET()

    def do_POST(self):
        return self.forward()

    def forward(self):
        match = ROUTE.match(self.path)
        if not match or not ipaddress.ip_address(match.group(1)).is_private:
            return self.send_error(404)
        host, port, path = match.group(1), int(match.group(2) or 80), match.group(3)
        if (self.command == "POST") != (path == "/api/command"):
            return self.send_error(405)
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0)) if self.command == "POST" else None
        headers = {k: self.headers[k] for k in ("Authorization", "Content-Type") if self.headers.get(k)}
        try:
            camera = http.client.HTTPConnection(host, port, timeout=3)
            camera.request(self.command, path, body=body, headers=headers)
            reply = camera.getresponse()
            data = reply.read()
            camera.close()
        except OSError:
            return self.send_error(502, "camera unreachable")
        self.send_response(reply.status)
        self.send_header("Content-Type", reply.getheader("Content-Type", "application/json"))
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):  # quiet: one line per page load, none per API call
        if not self.path.startswith("/camera/"):
            super().log_message(fmt, *args)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", type=int, default=8000)
    options = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", options.port), partial(Handler, directory=str(SITE)))
    print(f"web remote: http://127.0.0.1:{options.port}/remote/  (Ctrl-C to stop)", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
