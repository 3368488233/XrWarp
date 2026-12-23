#!/usr/bin/env python3
"""CI 矩阵用最小 RCON 客户端：执行一条或多条控制台命令并打印响应。"""
import socket
import struct
import sys
import time


def recvexact(s, n):
    b = b''
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise EOFError
        b += c
    return b


def readpkt(s):
    ln = struct.unpack('<i', recvexact(s, 4))[0]
    d = recvexact(s, ln)
    pid, ptype = struct.unpack('<ii', d[:8])
    return pid, ptype, d[8:-2].decode('utf-8', 'ignore')


def main():
    if len(sys.argv) < 4:
        print('用法：matrix-rcon.py <port> <password> <command>...', file=sys.stderr)
        sys.exit(2)
    port = int(sys.argv[1])
    password = sys.argv[2]
    commands = sys.argv[3:]
    deadline = time.time() + 15
    while True:
        try:
            s = socket.create_connection(('127.0.0.1', port), timeout=3)
            break
        except OSError:
            if time.time() > deadline:
                raise
            time.sleep(0.2)
    try:
        body = password.encode() + b'\x00\x00'
        pkt = struct.pack('<ii', 1, 3) + body
        s.sendall(struct.pack('<i', len(pkt)) + pkt)
        _, ptype, _ = readpkt(s)
        if ptype != 2:
            raise RuntimeError(f'RCON 认证失败（包类型 {ptype}）')
        for i, c in enumerate(commands, start=2):
            b = c.encode() + b'\x00\x00'
            pkt = struct.pack('<ii', i, 2) + b
            s.sendall(struct.pack('<i', len(pkt)) + pkt)
            chunks = []
            s.settimeout(1.0)
            end = time.time() + (15.0 if c.startswith('xrwarpadmin reload') else (4.0 if c.startswith('xrwarpadmin status') else 2.0))
            while time.time() < end:
                try:
                    _, _, payload = readpkt(s)
                    if payload:
                        chunks.append(payload)
                except socket.timeout:
                    if chunks:
                        break
                except EOFError:
                    break
            print('\n'.join(chunks))
            time.sleep(0.3)
    finally:
        s.close()


if __name__ == '__main__':
    main()
