#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
# SPDX-License-Identifier: GPL-3.0-only
"""Linux-only smoke test with a fake console on a real pseudo-terminal.

After mvn clean verify:
  python3 scripts/pty-smoke-test.py --jar target/davis-proxy.jar
  python3 scripts/pty-smoke-test.py --jar target/davis-proxy.jar --clock-sync --maintenance --persistent-cache --archive-catch-up
  python3 scripts/pty-smoke-test.py --jar target/davis-proxy.jar --archive-rollover
After mvn clean verify -Pbundled-runtime:
  python3 scripts/pty-smoke-test.py --launcher target/distribution/DavisProxy/bin/DavisProxy --clock-sync --maintenance --persistent-cache --archive-catch-up

No real station is accessed. Only the pseudo-terminal is written to.
"""
import argparse
import binascii
import datetime as dt
import os
from pathlib import Path
import pty
import select
import socket
import struct
import subprocess
import tempfile
import threading
import time
import tty

parser = argparse.ArgumentParser(description=__doc__)
group = parser.add_mutually_exclusive_group(required=True)
group.add_argument("--jar", help="Path to the built Maven executable JAR")
group.add_argument("--classpath", help="Alternative compiled classes and jSerialComm JAR classpath")
group.add_argument("--launcher", help="Path to the jpackage application launcher")
parser.add_argument("--clock-sync", action="store_true", help="Exercise automatic startup SETTIME before the daily schedule, and readback")
parser.add_argument("--persistent-cache", action="store_true", help="Exercise disk-backed restart and corrupt-cache recovery")
parser.add_argument("--archive-catch-up", action="store_true", help="Simulate logging during full and incremental archive transfers")
parser.add_argument("--archive-rollover", action="store_true", help="Simulate a full-ring pointer-zero DMPAFT anomaly and retry while clients stay live")
parser.add_argument("--maintenance", action="store_true", help="Exercise offline safe SETPER command")
args = parser.parse_args()
if args.archive_rollover and (args.archive_catch_up or args.persistent_cache or args.maintenance):
    parser.error("--archive-rollover is a standalone ring test (may be combined with --clock-sync)")
if args.launcher:
    java_command = [str(Path(args.launcher).resolve())]
elif args.jar:
    java_command = ["java", "-jar", args.jar]
else:
    java_command = ["java", "-cp", args.classpath, "uk.co.hosiene.weatherproxy.davis.DavisProxy"]

master, slave = pty.openpty()
tty.setraw(slave)
path = os.ttyname(slave)
with socket.socket() as probe:
    probe.bind(("127.0.0.1", 0))
    port = probe.getsockname()[1]

ack, wake, ok = b"\x06", b"\n\r", b"\n\rOK\n\r"


def crc(data):
    return data + struct.pack(">H", binascii.crc_hqx(data, 0))


def reply(data):
    # os.write is permitted to return a short write.
    while data:
        data = data[os.write(master, data):]


def loop(typ):
    data = bytearray(97)
    data[:3] = b"LOO"
    data[4] = typ
    struct.pack_into("<H", data, 5, len(archive_records) % 2560)
    data[95:97] = wake
    return crc(data)


def utc_now():
    return dt.datetime.now(dt.timezone.utc).replace(tzinfo=None, microsecond=0)


clock_base = utc_now() - dt.timedelta(minutes=5)
clock_at = time.monotonic()
interval = initial_interval = 1 if args.archive_catch_up or args.archive_rollover else 5
archive_time = clock_base - dt.timedelta(hours=1)
stamp = struct.pack("<HH", archive_time.day + archive_time.month * 32 + (archive_time.year - 2000) * 512,
                    archive_time.hour * 100 + archive_time.minute)
rawrecord = stamp + bytes(48)
def record_at(time, value):
    return struct.pack("<HH", time.day + time.month * 32 + (time.year - 2000) * 512,
                       time.hour * 100 + time.minute) + bytes([value]) + bytes(47)


archive_records = [rawrecord, record_at(archive_time + dt.timedelta(minutes=interval), 42)]
if args.archive_rollover:
    archive_time = clock_base - dt.timedelta(minutes=2562)
    archive_records = [record_at(archive_time + dt.timedelta(minutes=i), i % 256)
                       for i in range(2559)]
rollover_cancelled = threading.Event()
seen, clock_writes, archive_requests = [], [], []
stop = threading.Event()
failures = []


def device():
    global clock_base, clock_at, interval
    buf, phase = bytearray(), "command"
    try:
        while not stop.is_set():
            if not select.select([master], [], [], .1)[0]:
                continue
            buf.extend(os.read(master, 4096))
            while buf:
                if phase == "date":
                    if len(buf) < 6:
                        break
                    date = bytes(buf[:6])
                    del buf[:6]
                    assert binascii.crc_hqx(date, 0) == 0
                    archive_requests.append(date[:4])
                    # DMPAFT: find exact checkpoint, else send entire archive.
                    snapshot = list(archive_records[-2560:])
                    # The real console apparently announced a near-full download
                    # at pointer zero, despite a recent incremental checkpoint.
                    # Never send any pages for this synthetic anomaly: a correct
                    # proxy must cancel at the header, not ACK it.
                    if args.archive_rollover and len(archive_records) == 2560 and date[:4] != bytes(4):
                        reply(ack + crc(struct.pack("<HH", 513, 3)))
                        phase = "rollover_header"
                        continue
                    matches = [i for i, r in enumerate(snapshot) if r[:4] == date[:4]]
                    results = snapshot[matches[-1] + 1:] if matches else snapshot
                    if results:
                        pages = []
                        for start in range(0, len(results), 5):
                            chunk = results[start:start + 5]
                            pages.append(crc(bytes([len(pages) % 256]) + b"".join(chunk)
                                             + b"\xff" * (52 * (5 - len(chunk)) + 4)))
                        page_index = 0
                        reply(ack + crc(struct.pack("<HH", len(pages), 0)))
                        phase = "page"
                    else:
                        reply(ack + crc(bytes(4)))
                        phase = "command"
                    continue
                if phase == "rollover_header":
                    b = buf.pop(0)
                    assert b == 27, f"Expected ESC before first page ACK, got {b}"
                    rollover_cancelled.set()
                    phase = "command"
                    continue
                if phase == "page":
                    b = buf.pop(0)
                    if b == 6:
                        # The response pages were fixed at the DMPAFT header. Add
                        # two records during the initial download, and one more
                        # during the first incremental catch-up, after that header.
                        if args.archive_catch_up and page_index == 0 and len(archive_requests) in (1, 2):
                            for _ in range(2 if len(archive_requests) == 1 else 1):
                                index = len(archive_records)
                                archive_records.append(record_at(archive_time + dt.timedelta(minutes=index), 50 + index))
                        reply(pages[page_index])
                        page_index += 1
                        if page_index == len(pages):
                            phase = "command"
                    elif b == 27:
                        phase = "command"
                    else:
                        raise AssertionError(f"Unexpected archive byte {b}")
                    continue
                if phase == "clock":
                    if len(buf) < 8:
                        break
                    payload = bytes(buf[:8])
                    del buf[:8]
                    assert binascii.crc_hqx(payload, 0) == 0
                    second, minute, hour, day, month, year = payload[:6]
                    clock_base = dt.datetime(year + 1900, month, day, hour, minute, second)
                    clock_at = time.monotonic()
                    clock_writes.append(clock_base)
                    reply(ack)
                    phase = "command"
                    continue
                if buf[0] == 27:
                    buf.pop(0)
                    continue
                if b"\n" not in buf:
                    break
                cmd, _, remaining = buf.partition(b"\n")
                buf = bytearray(remaining)
                cmd = bytes(cmd)
                seen.append(cmd)
                if not cmd:
                    reply(wake)
                elif cmd in (b"NVER", b"VER", b"RXCHECK"):
                    result = {b"NVER": b"3.88", b"VER": b"Jun 1 2020", b"RXCHECK": b" 100 0 0 100 0"}[cmd]
                    reply(ok + result + wake)
                elif cmd == b"WRD\x12M":
                    reply(ack + b"\x10")
                elif cmd == b"GETTIME":
                    now = clock_base + dt.timedelta(seconds=int(time.monotonic() - clock_at))
                    reply(ack + crc(bytes([now.second, now.minute, now.hour, now.day, now.month, now.year - 1900])))
                elif cmd == b"SETTIME":
                    reply(ack)
                    phase = "clock"
                elif cmd == b"GETEE":
                    eeprom = bytearray(4096)
                    eeprom[0x2d] = interval
                    reply(ack + crc(eeprom))
                elif cmd == b"EEBRD 2D 01":
                    reply(ack + crc(bytes([interval])))
                elif cmd.startswith(b"SETPER "):
                    interval = int(cmd.split()[1])
                    archive_records.clear()
                    reply(ack)
                elif cmd == b"HILOWS":
                    reply(ack + crc(bytes(436)))
                elif cmd == b"DMPAFT":
                    reply(ack)
                    phase = "date"
                elif cmd.startswith(b"LOOP "):
                    reply(ack)
                    for _ in range(int(cmd.split()[1])):
                        reply(loop(0))
                        time.sleep(.2)
                elif cmd.startswith(b"LPS 2 "):
                    reply(ack + loop(1))
                else:
                    raise Exception(f"Unexpected command {cmd!r}")
    except OSError as exc:
        if not stop.is_set():
            failures.append(exc)
    except Exception as exc:
        failures.append(exc)


thread = threading.Thread(target=device, daemon=True)
thread.start()
config = f"serial.port={path}\ntcp.port={port}\narchive.enabled=true\n"
if args.clock_sync:
    config += "clock.sync.enabled=true\nclock.sync.time=23:59:59.999999999\nclock.sync.zone=UTC\n"
temp = tempfile.TemporaryDirectory()
cache_path = Path(temp.name) / "archive-cache.bin"
name = str(Path(temp.name) / "proxy.properties")
config += f"archive.cache.enabled={str(args.persistent_cache or args.archive_rollover).lower()}\n"
Path(name).write_text(config)

log = tempfile.TemporaryFile(mode="w+")
p = subprocess.Popen(java_command + [name], stdout=log, stderr=log)


def take(sock, n):
    result = b""
    while len(result) < n:
        part = sock.recv(n - len(result))
        if not part:
            raise EOFError()
        result += part
    return result


def stop_proxy():
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(6)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()


def maintenance(*options, expected_success=True):
    result = subprocess.run(java_command + list(options) + [name],
                            capture_output=True, text=True, timeout=20)
    print(result.stdout.strip(), result.stderr.strip())
    assert (result.returncode == 0) == expected_success, result
    return result


def wait_ready():
    for _ in range(200):
        if failures:
            raise failures[0]
        time.sleep(.15)
        s = None
        try:
            s = socket.create_connection(("127.0.0.1", port), .5)
            s.sendall(b"\n")
            if take(s, 2) == wake:
                break
            s.close()
        except (OSError, EOFError):
            if s:
                s.close()
    else:
        raise RuntimeError("Proxy did not start")

    s.settimeout(4)
    return s


def assert_archive(s, records):
    s.sendall(b"DMPAFT\n")
    assert take(s, 1) == ack
    s.sendall(crc(bytes(4)))
    assert take(s, 1) == ack
    header = take(s, 6)
    assert struct.unpack("<HH", header[:4]) == ((len(records) + 4) // 5, 0)
    for start in range(0, len(records), 5):
        s.sendall(ack)
        page = take(s, 267)
        chunk = records[start:start + 5]
        assert page[0] == (start // 5) % 256
        assert page[1:1 + len(chunk) * 52] == b"".join(chunk)
        assert binascii.crc_hqx(page, 0) == 0
    s.sendall(b"\n")
    assert take(s, 2) == wake


try:
    with wait_ready() as s:
        s.sendall(b"LOOP 2\n")
        assert take(s, 1) == ack
        assert take(s, 99) == loop(0)
        assert take(s, 99) == loop(0)
        assert_archive(s, archive_records)
        if args.archive_rollover:
            checkpoint = archive_records[-2][:4]
            assert cache_path.exists()
            before_cache = cache_path.read_bytes()
            before_requests = len(archive_requests)
            # Keep the same live TCP session open throughout the rollover.
            s.sendall(b"LOOP 20\n")
            assert take(s, 1) == ack
            assert take(s, 99) == loop(0)
            archive_records.append(record_at(archive_time + dt.timedelta(minutes=2559), 255))
            started = time.monotonic()
            received_zero = False
            # More than the default 8-second LOOP1 expiry: fresh physical LOOP
            # packets must keep arriving while the logger is still at zero.
            for _ in range(9):
                packet = take(s, 99)
                assert binascii.crc_hqx(packet, 0) == 0
                received_zero |= struct.unpack_from("<H", packet, 5)[0] == 0
            assert time.monotonic() - started > 8
            assert received_zero
            assert rollover_cancelled.is_set()
            assert len(archive_requests) == before_requests + 1, archive_requests
            assert archive_requests[-1] == checkpoint
            assert cache_path.read_bytes() == before_cache, "Cancelled transfer modified disk checkpoint"
            archive_records.append(record_at(archive_time + dt.timedelta(minutes=2560), 0))
            received_one = False
            for _ in range(10):
                packet = take(s, 99)
                assert binascii.crc_hqx(packet, 0) == 0
                received_one |= struct.unpack_from("<H", packet, 5)[0] == 1
            assert received_one
            assert archive_requests[-1] == checkpoint, "Retry did not use original verified checkpoint"
            assert len(archive_requests) == before_requests + 2, archive_requests
            assert_archive(s, archive_records[-2560:])
            assert cache_path.read_bytes() != before_cache
            print("PASS: 513-page pointer-zero anomaly cancelled before ACK; TCP LOOP session uninterrupted; unchanged cache and checkpoint, then verified both new records and 2560 retained on advance")
        if args.archive_catch_up:
            assert len(archive_records) == 5
            assert archive_requests[:3] == [bytes(4), archive_records[0][:4], archive_records[2][:4]]
            print("PASS: two records logged during full transfer and one during catch-up were present before clients connected")

        if args.clock_sync:
            assert len(clock_writes) == 1
            assert seen.index(b"SETTIME") < seen.index(b"DMPAFT")
            assert abs((clock_writes[0] - utc_now()).total_seconds()) < 30
            s.sendall(b"GETTIME\n")
            assert take(s, 1) == ack
            clock_packet = take(s, 8)
            assert binascii.crc_hqx(clock_packet, 0) == 0
            second, minute, hour, day, month, year = clock_packet[:6]
            readback = dt.datetime(year + 1900, month, day, hour, minute, second)
            assert abs((readback - utc_now()).total_seconds()) < 5
            print("PASS: exactly one startup SETTIME before scheduled daily check and archive download, verified cached GETTIME")
        else:
            assert not clock_writes

    print("PASS: native jSerialComm PTY, physical polling, and TCP LOOP/DMPAFT round trip")
    if args.persistent_cache:
        assert cache_path.exists(), "Archive was not persisted"
        assert archive_requests[0] == bytes(4)
        # Unclean exit: cache must already be on disk, not written on shutdown.
        p.kill()
        p.wait(timeout=6)
        checkpoint = archive_records[-2][:4]
        archive_records.append(record_at(archive_time + dt.timedelta(minutes=len(archive_records) * interval), 43))
        before = len(archive_requests)
        p = subprocess.Popen(java_command + [name], stdout=log, stderr=log)
        with wait_ready() as s:
            assert_archive(s, archive_records)
            assert archive_requests[before] == checkpoint, "Restart did not request the penultimate record"
            assert bytes(4) not in archive_requests[before:], "Unexpected full download on restart"
        stop_proxy()
        print("PASS: archive survived forced process termination; restart fetched overlap and new record only")

        # Test a logger cleared/replaced at the same interval (no overlap).
        archive_records[:] = [record_at(archive_time + dt.timedelta(minutes=20), 80),
                              record_at(archive_time + dt.timedelta(minutes=25), 81)]
        before = len(archive_requests)
        p = subprocess.Popen(java_command + [name], stdout=log, stderr=log)
        with wait_ready() as s:
            assert_archive(s, archive_records)
            assert archive_requests[before] != bytes(4)
            assert bytes(4) in archive_requests[before:]
        stop_proxy()
        print("PASS: missing overlap triggered full rebuild without old records")

        # Test a torn/corrupt file. It should not be offered to clients.
        cache_path.write_bytes(b"corrupt cache")
        before = len(archive_requests)
        p = subprocess.Popen(java_command + [name], stdout=log, stderr=log)
        with wait_ready() as s:
            assert_archive(s, archive_records)
            assert archive_requests[before] == bytes(4)
        stop_proxy()
        print("PASS: corrupted checkpoint safely rebuilt")
    else:
        assert cache_path.exists() == args.archive_rollover
        stop_proxy()

    if args.maintenance:
        # Station is now idle; only the maintenance CLI opens its serial device.
        assert f"{initial_interval} minutes" in maintenance("--get-logger-interval").stdout
        maintenance("--set-logger-interval", str(initial_interval), "--confirm-clear-archive")
        if args.persistent_cache:
            assert cache_path.exists(), "No-op SETPER deleted cache"
        assert not any(cmd.startswith(b"SETPER ") for cmd in seen)
        maintenance("--set-logger-interval", "10", expected_success=False)
        assert not any(cmd.startswith(b"SETPER ") for cmd in seen)
        maintenance("--set-logger-interval", "10", "--confirm-clear-archive")
        assert seen.count(b"SETPER 10") == 1
        assert not cache_path.exists(), "SETPER must invalidate cache"
        assert "10 minutes" in maintenance("--get-logger-interval").stdout
        print("PASS: offline SETPER is confirmed, no-op guarded, sent once, and verified")

    if failures:
        raise failures[0]
finally:
    stop_proxy()
    stop.set()
    thread.join(timeout=2)
    log.seek(0)
    print(log.read()[-5000:])
    print("Station commands:", seen[:80])
    temp.cleanup()
    log.close()
    os.close(master)
    os.close(slave)
