#!/usr/bin/env python3
import subprocess, time, re, os, csv, sys, socket, struct

PORT = 25597
PID = subprocess.check_output("ss -ltnp 2>/dev/null | grep ':25597' | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2", shell=True, text=True).strip()
OUT = "/tmp/xr-load-samples.csv"
RAW = "/tmp/xr-load.log"
DURATION = int(sys.argv[1]) if len(sys.argv) > 1 else 600
INTERVAL = 5.0

def recv_exact(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c: raise EOFError
        b += c
    return b

def read_pkt(s):
    ln = struct.unpack('<i', recv_exact(s, 4))[0]
    d = recv_exact(s, ln)
    rid, typ = struct.unpack('<ii', d[:8])
    return rid, typ, d[8:-2].decode('utf-8', 'ignore')

def rcon_batch(cmds):
    s = socket.create_connection(('127.0.0.1', PORT), timeout=10); s.settimeout(20)
    pkt = struct.pack('<ii', 1, 3) + b'journey\x00\x00'
    s.sendall(struct.pack('<i', len(pkt)) + pkt); read_pkt(s)
    out = []
    rid = 10
    for cmd in cmds:
        body = cmd.encode() + b'\x00\x00'
        pkt = struct.pack('<ii', rid, 2) + body
        s.sendall(struct.pack('<i', len(pkt)) + pkt)
        resp = ''
        try:
            while True:
                r, t, payload = read_pkt(s)
                if r == rid:
                    resp += payload
                    break
        except Exception as e:
            resp = f'<rcon-error {e}>'
        out.append(resp)
        rid += 1
    s.close()
    return out

def strip(s): return re.sub(r'§.', '', s)

def proc_stats():
    rss = threads = 0
    try:
        for line in open(f"/proc/{PID}/status"):
            if line.startswith("VmRSS:"): rss = int(line.split()[1])
            if line.startswith("Threads:"): threads = int(line.split()[1])
    except Exception: pass
    try: fds = len(os.listdir(f"/proc/{PID}/fd"))
    except Exception: fds = 0
    return rss, threads, fds

start = time.time(); sample = 0
log = open(RAW, "w", buffering=1)
log.write(f"=== load test start {time.strftime('%Y-%m-%d %H:%M:%S')} pid={PID} duration={DURATION}s interval={INTERVAL}s ===\n")
with open(OUT, "w", newline="") as f:
    w = csv.writer(f)
    w.writerow(["t_sec","tps_1m","mspt_avg_5s","mspt_max_1m","rss_kb","threads","fds",
                "search_start","search_success","search_timeout","search_error",
                "chunks_load","backpressure_skip","active_search","in_flight","bad_spots",
                "world_queue","world_inflight","world_generated","world_bp","world_expired","world_discard","world_wait_timeout"])
    while True:
        elapsed = time.time() - start
        if elapsed >= DURATION: break
        try:
            raw_list = rcon_batch(["xrwarpadmin pool scan world 200", "tps", "mspt", "xrwarpadmin rtpstats", "xrwarpadmin pool"])
        except Exception as e:
            log.write(f"t={elapsed:.1f}s rcon error: {e}\n"); time.sleep(1); continue
        raw = "\n".join(f">>> {c}\n{r}" for c, r in zip(["scan","tps","mspt","rtpstats","pool"], raw_list))
        text = strip(raw)
        t = re.search(r'TPS from last 1m, 5m, 15m: ([\d.]+)', text)
        m = re.search(r'from last 5s, 10s, 1m:\s*[^0-9]*([\d.]+)/[\d.]+/[\d.]+,\s*([\d.]+)/[\d.]+/[\d.]+,\s*([\d.]+)/[\d.]+/([\d.]+)', text)
        s_start = re.search(r'搜索：开始=(\d+)，成功=(\d+)，无落点=(\d+)，超时=(\d+)，取消=(\d+)，异常=(\d+)', text)
        c = re.search(r'区块：加载=(\d+)，检查列=(\d+)，背压跳过=(\d+)，活跃搜索=(\d+)', text)
        bp = re.search(r'背压：\S*?，在途=(\d+)/(\d+)，需求补货=\S+，坏点=(\d+) 条', text)
        wpool = re.search(r'区域 world[^\n]*队列=(\d+)（目标[^\n]*在途=(\d+)[^\n]*入库=(\d+)[^\n]*背压=(\d+)[^\n]*过期=(\d+)[^\n]*队列丢弃=(\d+)[^\n]*等待超时=(\d+)', text)
        rss, threads, fds = proc_stats()
        row = [round(elapsed,1), float(t.group(1)) if t else "", float(m.group(1)) if m else "", float(m.group(4)) if m else "",
               rss, threads, fds,
               int(s_start.group(1)) if s_start else "", int(s_start.group(2)) if s_start else "", int(s_start.group(4)) if s_start else "", int(s_start.group(6)) if s_start else "",
               int(c.group(1)) if c else "", int(c.group(3)) if c else "", int(c.group(4)) if c else "",
               int(bp.group(1)) if bp else "", int(bp.group(3)) if bp else "",
               int(wpool.group(1)) if wpool else "", int(wpool.group(2)) if wpool else "", int(wpool.group(3)) if wpool else "",
               int(wpool.group(4)) if wpool else "", int(wpool.group(5)) if wpool else "", int(wpool.group(6)) if wpool else "", int(wpool.group(7)) if wpool else ""]
        w.writerow(row); f.flush()
        if sample % 12 == 0: log.write(f"--- t={elapsed:.1f}s ---\n{raw}\n")
        sample += 1
        nxt = start + sample * INTERVAL
        d = nxt - time.time()
        if d > 0: time.sleep(d)
log.write(f"=== load test end {time.strftime('%Y-%m-%d %H:%M:%S')} samples={sample} ===\n")
print("DONE", sample)
