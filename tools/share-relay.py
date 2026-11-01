#!/usr/bin/env python3
"""
Relais de partage de position MarineNav — à auto-héberger sur TON serveur (VPS, NAS, Raspberry…).

Protocole : TCP, une ligne JSON par message (UTF-8 + '\n') :
  {"t":"pos","id":"Nom","lat":42.7,"lon":9.4,"cog":85,"sog":5.2,"hdg":80,"at":1700000000000}
  {"t":"hello","id":"Nom"}  -> reponse {"t":"peers","ids":[...]} + dernieres positions connues
  {"t":"bye","id":"Nom"}

Le relais garde la derniere position de chaque id (expiree apres 3 min) et la rediffuse a tous.

Lancement :  python3 tools/share-relay.py [--port 8400] [--host 0.0.0.0]
Derriere un reverse proxy (nginx/Caddy) en TLS recommande pour Internet :
  location /share { proxy_pass http://127.0.0.1:8400; proxy_set_header Upgrade $http_upgrade; }
"""
import argparse
import json
import socket
import threading
import time

STALE_S = 180  # 3 min
peers = {}     # id -> {"lat","lon","cog","sog","hdg","at"}
lock = threading.Lock()
clients = set()


def broadcast(line, exclude=None):
    with lock:
        targets = [c for c in clients if c is not exclude]
    for c in targets:
        try:
            c.sendall((line + "\n").encode("utf-8"))
        except OSError:
            pass


def read_lines(conn):
    buf = b""
    while True:
        try:
            chunk = conn.recv(4096)
        except OSError:
            return
        if not chunk:
            return
        buf += chunk
        while b"\n" in buf:
            line, buf = buf.split(b"\n", 1)
            yield line.decode("utf-8", "replace")


def handle(conn):
    my_id = None
    with lock:
        clients.add(conn)
    try:
        for line in read_lines(conn):
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except json.JSONDecodeError:
                continue
            t = msg.get("t")
            if t == "pos" and "id" in msg and "lat" in msg and "lon" in msg:
                my_id = msg["id"]
                with lock:
                    peers[msg["id"]] = {k: msg.get(k) for k in ("lat", "lon", "cog", "sog", "hdg", "at")}
                    snapshot = dict(peers)
                broadcast(line)
            elif t == "hello":
                my_id = msg.get("id")
                with lock:
                    now = time.time() * 1000
                    ids = [k for k, v in peers.items() if now - (v.get("at") or 0) <= STALE_S * 1000]
                    known = [dict(v, t="pos", id=k) for k, v in peers.items() if k in ids]
                try:
                    conn.sendall((json.dumps({"t": "peers", "ids": ids}) + "\n").encode())
                    for p in known:
                        conn.sendall((json.dumps(p) + "\n").encode())
                except OSError:
                    return
            elif t == "bye" and "id" in msg:
                with lock:
                    peers.pop(msg["id"], None)
    except OSError:
        pass
    finally:
        with lock:
            clients.discard(conn)
            if my_id:
                peers.pop(my_id, None)
        conn.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8400)
    args = ap.parse_args()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, args.port))
    srv.listen(64)
    print(f"relais MarineNav sur {args.host}:{args.port}")
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
