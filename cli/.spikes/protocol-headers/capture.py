import socket, sys
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("127.0.0.1", 18080)); s.listen(4)
for _ in range(int(sys.argv[1])):
    c, _ = s.accept(); c.settimeout(2); data = b""
    try:
        while b"\r\n\r\n" not in data:
            chunk = c.recv(4096)
            if not chunk: break
            data += chunk
    except socket.timeout:
        pass
    head = data.split(b"\r\n\r\n")[0].decode(errors="replace")
    print("----"); print(head.replace("Bearer fake-token", "Bearer <redacted>"))
    body = b'{"result":"ok"}'
    c.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\nConnection: close\r\n\r\n" % len(body) + body)
    c.close()
