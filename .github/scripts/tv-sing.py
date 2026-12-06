#!/usr/bin/env python3
"""Usage: tv-sing.py <host> <port> <seconds>

Plays the phone's part of singing through a TV running Peerlude (cast/TvSender.kt): the scene with lyrics every
half second and a 440 Hz tone as 5 ms PCM packets in real time, as the app sends them. Prints how long the TV
holds a packet until it is heard (its queue and output, from its answers) and the network's share."""
import json
import math
import socket
import statistics
import struct
import sys
import time

host, port, seconds = sys.argv[1], int(sys.argv[2]), float(sys.argv[3])
rate, frames = 44100, 220
scene = b"\x02" + json.dumps(
    {"title": "CI song", "artist": "CI singer", "lines": [[0, "First line"], [2000, "Second line"]]}
).encode()
sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.setblocking(False)
sent, holds, trips = {}, [], []
seq, scene_at = 0, 0.0
start = due = time.monotonic()
while time.monotonic() - start < seconds:
    now = time.monotonic()
    if now - scene_at > 0.5:
        sock.sendto(scene, (host, port))
        scene_at = now
    tone = [int(8000 * math.sin(2 * math.pi * 440 * (seq * frames + i) / rate)) for i in range(frames)]
    pcm = struct.pack("<%dh" % (frames * 2), *[s for s in tone for _ in (0, 1)])
    header = struct.pack(">biibq", 1, seq, rate, 2, seq * frames * 1000 // rate)
    sent[seq] = time.monotonic()
    sock.sendto(header + pcm, (host, port))
    seq += 1
    due += frames / rate
    while True:
        try:
            data = sock.recv(64)
        except BlockingIOError:
            break
        if data[0] == 3:
            echoed, hold, _ = struct.unpack(">iiq", data[1:17])
            if echoed >= 0:
                holds.append(hold)
                trips.append((time.monotonic() - sent[echoed]) * 1000)
    time.sleep(max(0.0, due - time.monotonic()))
print(f"Sent {seq} packets, {len(holds)} answers")
print(f"METRIC tv_sing_tv_ms={statistics.median(holds) if holds else 'none'}")
print(f"METRIC tv_sing_network_ms={round(statistics.median(trips) / 2, 1) if trips else 'none'}")
