# SPDX-License-Identifier: Apache-2.0
"""Loopback-only fake Protect HTTPS+RTSPS with synthetic video/audio and fault control.

No network service outside the host loopback, no credentials from the environment,
no actual camera or lock. ADB reverse reaches these ports from a test device.
"""
import hashlib
import http.server
import json
import re
import select
import socket
import socketserver
import ssl
import struct
import subprocess
import threading
import time
from pathlib import Path



def video_frame(width, height):
    data = subprocess.check_output([
        'ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', f'color=c=red:s={width}x{height}:r=10',
        '-frames:v', '1', '-an', '-c:v', 'libx264', '-threads', '1', '-tune', 'zerolatency',
        '-profile:v', 'baseline', '-level', '3.0', '-pix_fmt', 'yuv420p', '-g', '1', '-f', 'h264', '-'])
    nals = [nal for nal in re.split(b'\x00\x00\x00?\x01', data) if nal]
    assert {7, 8, 5} <= {nal[0] & 31 for nal in nals}
    return nals


def audio_frames():
    data = subprocess.check_output([
        'ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'anullsrc=r=16000:cl=mono',
        '-frames:a', '4', '-c:a', 'aac', '-f', 'adts', '-'])
    frames = []
    while data:
        assert len(data) >= 7 and data[0] == 255 and data[1] & 0xF0 == 0xF0
        size = ((data[3] & 3) << 11) | (data[4] << 3) | (data[5] >> 5)
        header = 7 if data[1] & 1 else 9
        assert header < size <= len(data)
        frames.append(data[header:size])
        data = data[size:]
    return frames


def rtp(channel, payload, sequence, timestamp, marker):
    kind = 96 if channel == 0 else 97
    packet = struct.pack('!BBHII', 0x80, kind | (0x80 if marker else 0), sequence & 65535,
                         timestamp & 0xFFFFFFFF, channel + 1234) + payload
    return struct.pack('!BBH', 0x24, channel, len(packet)) + packet


class ThreadedServer(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = True


class Fixture:
    def __init__(self, path):
        self.lock = threading.Lock()
        self.phase = 'hold'
        self.epoch = 0
        self.plays = self.talk_requests = self.active = self.api_requests = 0
        self.errors = []
        self.a = video_frame(160, 112)
        self.b = video_frame(192, 128)
        self.params = [nal for nal in self.b if nal[0] & 31 in (7, 8)]
        self.audio = audio_frames()
        self.servers = []
        self.tls, self.pin = self.certificate(path, 'api', 'localhost')
        self.stream_tls, self.stream_pin = self.certificate(path, 'stream', 'unifi.local')

    @staticmethod
    def certificate(path, name, subject):
        key, cert = Path(path) / f'{name}.key', Path(path) / f'{name}.pem'
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                        '-subj', f'/CN={subject}', '-keyout', str(key), '-out', str(cert)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        der = subprocess.check_output(['openssl', 'x509', '-in', str(cert), '-outform', 'DER'])
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        return context, hashlib.sha256(der).hexdigest()

    def state(self):
        with self.lock:
            return f'{self.plays},{self.active},{self.talk_requests},{self.api_requests}'

    def command(self, value):
        with self.lock:
            if value == 'drop':
                self.epoch += 1
                self.phase = 'hold'
            elif value in ('hold', 'a', 'params', 'b', 'split'):
                self.phase = value
            else:
                raise ValueError('unknown fixture command')
        return 'ok'

    def enter(self):
        fixture = self

        class Control(socketserver.StreamRequestHandler):
            def handle(self):
                command = self.rfile.readline(128).decode('ascii').strip()
                response = fixture.state() if command == 'state' else fixture.command(command)
                self.wfile.write((response + '\n').encode('ascii'))

        class Api(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def answer(self, code, body):
                data = json.dumps(body).encode()
                self.send_response(code)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                with fixture.lock:
                    fixture.api_requests += 1
                if self.headers.get('X-API-KEY') != 'fixture-only-key':
                    self.answer(403, {})
                elif self.path == '/proxy/protect/integration/v1/cameras':
                    self.answer(200, [{'id': 'fixture', 'name': 'Synthetic doorbell', 'isDoorbell': True}])
                elif self.path == '/proxy/protect/integration/v1/cameras/fixture/rtsps-stream':
                    self.answer(200, {'medium': f'rtsps://127.0.0.1:{fixture.rtsp_port}/fixture%2Fopaque'})
                else:
                    self.answer(404, {})

            def do_POST(self):
                with fixture.lock:
                    fixture.talk_requests += 1
                self.answer(403, {})  # A fixture must never transmit microphone audio.

        class Rtsp(socketserver.BaseRequestHandler):
            def handle(self):
                try:
                    with fixture.stream_tls.wrap_socket(self.request, server_side=True) as conn:
                        conn.settimeout(8)
                        self.session(conn)
                except (OSError, EOFError):
                    pass  # Deliberate disconnects and cancellation.
                except Exception as error:
                    with fixture.lock:
                        fixture.errors.append(repr(error))

            def session(self, conn):
                with conn.makefile('rb') as file:
                    def request():
                        line = file.readline(8192)
                        if not line:
                            raise EOFError()
                        method, target, _ = line.decode('ascii').strip().split(' ')
                        assert '/fixture%2Fopaque' in target, 'RTSP escaped token was not preserved'
                        headers = {}
                        while True:
                            line = file.readline(8192)
                            if line == b'\r\n':
                                break
                            if not line:
                                raise EOFError()
                            name, value = line.decode('ascii').split(':', 1)
                            headers[name.lower()] = value.strip()
                        assert 'x-api-key' not in headers
                        return method, headers

                    def reply(headers, extra='', body=b''):
                        conn.sendall((f'RTSP/1.0 200 OK\r\nCSeq: {headers["cseq"]}\r\n'
                                      + extra + f'Content-Length: {len(body)}\r\n\r\n').encode() + body)

                    method, headers = request()
                    assert method == 'DESCRIBE'
                    sdp = ('v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n'
                           'a=fmtp:96 packetization-mode=1\r\na=control:trackID=0\r\n'
                           'm=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000/1\r\n'
                           'a=fmtp:97 config=1408; sizeLength=13; indexLength=3; indexDeltaLength=3\r\n'
                           'a=control:trackID=1\r\n').encode()
                    reply(headers, 'Content-Type: application/sdp\r\n', sdp)
                    for channel in (0, 2):
                        method, headers = request()
                        assert method == 'SETUP' and f'interleaved={channel}-{channel + 1}' in headers['transport']
                        reply(headers, f'Session: fixture\r\nTransport: {headers["transport"]}\r\n')
                    method, headers = request()
                    assert method == 'PLAY'
                    reply(headers, 'Session: fixture\r\n')
                    with fixture.lock:
                        epoch = fixture.epoch
                        fixture.plays += 1
                        fixture.active += 1
                    seq, aseq, stamp, astamp, ai = 0, 0, 0, 0, 0
                    last = None
                    try:
                        while True:
                            with fixture.lock:
                                phase, current_epoch = fixture.phase, fixture.epoch
                            if epoch != current_epoch:
                                # EOF/RST, not an RTSP error, exercises reconnect policy.
                                return
                            if conn.pending() or select.select([conn], [], [], 0)[0]:
                                method, headers = request()
                                assert method == 'GET_PARAMETER'
                                reply(headers, 'Session: fixture\r\n')
                            # Keep sending silent AAC even before video/while holding a keyframe.
                            audio = fixture.audio[ai % len(fixture.audio)]
                            payload = struct.pack('!HH', 16, len(audio) << 3) + audio
                            packet = rtp(2, payload, aseq, astamp, True)
                            if phase == 'split':
                                # Separate TLS writes across interleaved header/body.
                                conn.sendall(packet[:3]); time.sleep(.002); conn.sendall(packet[3:])
                            else:
                                conn.sendall(packet)
                            aseq += 1; astamp += 1024; ai += 1
                            nals = fixture.a if phase == 'a' else fixture.b if phase in ('b', 'split') else (
                                fixture.params if phase == 'params' and last != phase else [])
                            for index, nal in enumerate(nals):
                                packet = rtp(0, nal, seq, stamp, index == len(nals) - 1)
                                if phase == 'split':
                                    conn.sendall(packet[:3]); conn.sendall(packet[3:])
                                else:
                                    conn.sendall(packet)
                                seq += 1
                            stamp += 5760  # 64 ms, matching the AAC packet duration.
                            last = phase
                            time.sleep(.064)
                    finally:
                        with fixture.lock:
                            fixture.active -= 1

        rtsp = ThreadedServer(('127.0.0.1', 0), Rtsp)
        self.rtsp_port = rtsp.server_address[1]
        api = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Api)
        api.socket = self.tls.wrap_socket(api.socket, server_side=True)
        self.api_port = api.server_address[1]
        control = ThreadedServer(('127.0.0.1', 0), Control)
        self.control_port = control.server_address[1]
        for server in (rtsp, api, control):
            self.servers.append(server)
            threading.Thread(target=server.serve_forever, daemon=True).start()
        return self

    def __enter__(self):
        return self.enter()

    def __exit__(self, *_):
        for server in reversed(self.servers):
            server.shutdown()
            server.server_close()
