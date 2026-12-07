#!/usr/bin/env python3
"""Deterministic RTSP chaos server for testing PiPup RTSP playback resilience.

Generates cached H.264 (Baseline 640x360) and AAC-LC (16 kHz mono) fixtures once
via ffmpeg and serves them over RFC 2326 RTSP with RFC 6184 (H.264) and RFC 3640
(AAC-hbr) RTP packetization (TCP interleaved and UDP).

Fault scenarios are selected via the RTSP URL path (optional ?run=<token> isolates
per-test attempt counters):
  /healthy          Immediate H.264 + AAC live stream.
  /wakeup-12s       1 H.264 IDR pre-roll still + 12s silence, then live stream
                    (any /wakeup-<N>s duration is supported).
  /coldstart-404    First 2 DESCRIBE requests return 404; attempt 3+ succeeds.
  /audio-eof        Streams H.264 + AAC for ~1.5s then injects a malformed AAC
                    RTP packet to trigger an audio track failure when audio is
                    set up; streams cleanly when client retries video-only.
  /reject-tcp-461   Rejects TCP SETUP with 461 Unsupported Transport; accepts UDP.
  /midstream-eof    Streams 2.5s then drops TCP on first attempt; succeeds on retry.
  /blackhole-rtp    Accepts PLAY 200 OK then sends zero RTP packets.
  /auth-401         Returns 401 Unauthorized on DESCRIBE.
"""

import argparse
import base64
import os
import re
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
from urllib.parse import parse_qs, urlparse

RTP_MTU = 1200
VIDEO_CLOCK = 90000
VIDEO_FPS = 15
VIDEO_TS_STEP = VIDEO_CLOCK // VIDEO_FPS
AUDIO_CLOCK = 16000
AUDIO_SAMPLES_PER_FRAME = 1024
AAC_CONFIG_HEX = "1408"  # AAC-LC, 16 kHz, mono
DEFAULT_CACHE_DIR = "/tmp/pipup_rtsp_chaos"
DEFAULT_PORT = 18554
WAKEUP_PATH_RE = re.compile(r"^/wakeup(?:[-_](\d+(?:\.\d+)?)s?)?$")
H264_ENCODE_ARGS = [
    "-c:v", "libx264",
    "-profile:v", "baseline",
    "-level", "3.1",
    "-pix_fmt", "yuv420p",
]


def log(msg: str, verbose_only: bool = False, verbose: bool = False) -> None:
    """Print a timestamped log line to stdout.

    Args:
        msg: Message to emit.
        verbose_only: When True, emit only if ``verbose`` is enabled.
        verbose: Whether verbose logging is active.
    """
    if verbose_only and not verbose:
        return
    ts = time.strftime("%H:%M:%S")
    print(f"[{ts}] {msg}", flush=True)


def run_ffmpeg(args: list[str]) -> None:
    """Execute ffmpeg synchronously and raise on non-zero exit status.

    Args:
        args: Arguments passed after ``ffmpeg -hide_banner -loglevel error -y``.

    Raises:
        RuntimeError: If ffmpeg exits with a non-zero return code.
    """
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", *args]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg failed ({proc.returncode}): {proc.stderr.strip()}")


def split_annex_b_nals(data: bytes) -> list[bytes]:
    """Split an Annex-B H.264 byte stream into individual NAL units.

    Args:
        data: Raw Annex-B H.264 bitstream bytes.

    Returns:
        List of NAL unit payloads without start codes.
    """
    nals: list[bytes] = []
    n = len(data)
    i = 0
    starts: list[tuple[int, int]] = []
    while i < n - 3:
        if data[i] == 0 and data[i + 1] == 0:
            if data[i + 2] == 1:
                starts.append((i, 3))
                i += 3
                continue
            if i + 3 < n and data[i + 2] == 0 and data[i + 3] == 1:
                starts.append((i, 4))
                i += 4
                continue
        i += 1
    for idx, (pos, sc_len) in enumerate(starts):
        end = starts[idx + 1][0] if idx + 1 < len(starts) else n
        nal = data[pos + sc_len : end]
        if nal:
            nals.append(nal)
    return nals


def group_access_units(nals: list[bytes]) -> tuple[bytes, bytes, list[list[bytes]]]:
    """Group H.264 NAL units into access units and extract SPS/PPS.

    Args:
        nals: Sequence of raw H.264 NAL units.

    Returns:
        Tuple of ``(sps, pps, access_units)``.

    Raises:
        RuntimeError: If SPS, PPS, or video slice NAL units are missing.
    """
    sps = b""
    pps = b""
    units: list[list[bytes]] = []
    pending_params: list[bytes] = []
    for nal in nals:
        nal_type = nal[0] & 0x1F
        if nal_type == 7:
            sps = nal
            pending_params.append(nal)
        elif nal_type == 8:
            pps = nal
            pending_params.append(nal)
        elif nal_type in (1, 5):
            au = [*pending_params, nal]
            pending_params = []
            units.append(au)
    if not sps or not pps or not units:
        raise RuntimeError("Failed to extract SPS/PPS/frames from H.264 fixture")
    return sps, pps, units


def parse_adts_frames(data: bytes) -> list[bytes]:
    """Extract raw AAC access units from an ADTS byte stream.

    Args:
        data: Raw ADTS AAC stream bytes.

    Returns:
        List of raw AAC frames with ADTS headers stripped.

    Raises:
        RuntimeError: If no valid ADTS frames can be parsed.
    """
    frames: list[bytes] = []
    i = 0
    n = len(data)
    while i + 7 <= n:
        if data[i] == 0xFF and (data[i + 1] & 0xF0) == 0xF0:
            protection_absent = data[i + 1] & 0x01
            header_len = 7 if protection_absent else 9
            frame_len = (
                ((data[i + 3] & 0x03) << 11)
                | (data[i + 4] << 3)
                | ((data[i + 5] & 0xE0) >> 5)
            )
            if frame_len <= header_len or i + frame_len > n:
                break
            frames.append(data[i + header_len : i + frame_len])
            i += frame_len
        else:
            i += 1
    if not frames:
        raise RuntimeError("Failed to extract AAC frames from ADTS fixture")
    return frames


class MediaFixtures:
    """Cache and load pre-roll H.264, live H.264, and AAC-LC test fixtures."""

    def __init__(self, cache_dir: str) -> None:
        """Initialize fixture files in ``cache_dir``, generating them if absent.

        Args:
            cache_dir: Directory path used to cache generated media assets.
        """
        os.makedirs(cache_dir, exist_ok=True)
        preroll_path = os.path.join(cache_dir, "preroll.h264")
        live_path = os.path.join(cache_dir, "live.h264")
        aac_path = os.path.join(cache_dir, "silence.aac")

        if not os.path.isfile(preroll_path) or os.path.getsize(preroll_path) == 0:
            run_ffmpeg([
                "-f", "lavfi",
                "-i", "smptebars=size=640x360:rate=15:duration=0.2",
                "-frames:v", "1",
                *H264_ENCODE_ARGS,
                "-x264-params", "repeat-headers=1:annexb=1:bframes=0",
                "-f", "h264",
                preroll_path,
            ])

        if not os.path.isfile(live_path) or os.path.getsize(live_path) == 0:
            run_ffmpeg([
                "-f", "lavfi",
                "-i", f"testsrc2=size=640x360:rate={VIDEO_FPS}:duration=5",
                *H264_ENCODE_ARGS,
                "-g", str(VIDEO_FPS),
                "-keyint_min", str(VIDEO_FPS),
                "-x264-params", "repeat-headers=1:annexb=1:bframes=0:scenecut=0",
                "-f", "h264",
                live_path,
            ])

        if not os.path.isfile(aac_path) or os.path.getsize(aac_path) == 0:
            run_ffmpeg([
                "-f", "lavfi",
                "-i", f"sine=frequency=440:sample_rate={AUDIO_CLOCK}:duration=5",
                "-ac", "1",
                "-c:a", "aac",
                "-profile:a", "aac_low",
                "-b:a", "32k",
                "-f", "adts",
                aac_path,
            ])

        with open(preroll_path, "rb") as fh:
            p_sps, p_pps, p_units = group_access_units(split_annex_b_nals(fh.read()))
        with open(live_path, "rb") as fh:
            l_sps, l_pps, l_units = group_access_units(split_annex_b_nals(fh.read()))
        with open(aac_path, "rb") as fh:
            aac_frames = parse_adts_frames(fh.read())

        self.sps = l_sps or p_sps
        self.pps = l_pps or p_pps
        self.preroll_unit = p_units[0]
        self.live_units = l_units
        self.aac_frames = aac_frames

    def build_sdp(self, include_audio: bool = True) -> str:
        """Build an SDP description matching the cached H.264/AAC fixtures.

        Args:
            include_audio: Whether to include the AAC-hbr audio media section.

        Returns:
            CRLF-terminated SDP document string.
        """
        profile_level = (
            f"{self.sps[1]:02x}{self.sps[2]:02x}{self.sps[3]:02x}"
            if len(self.sps) >= 4
            else "42e01f"
        )
        sprop = (
            base64.b64encode(self.sps).decode("ascii")
            + ","
            + base64.b64encode(self.pps).decode("ascii")
        )
        lines = [
            "v=0",
            "o=- 1 1 IN IP4 127.0.0.1",
            "s=PiPup RTSP Chaos Stream",
            "t=0 0",
            "a=control:*",
            "m=video 0 RTP/AVP 96",
            "c=IN IP4 0.0.0.0",
            "a=rtpmap:96 H264/90000",
            (
                f"a=fmtp:96 packetization-mode=1;profile-level-id={profile_level};"
                f"sprop-parameter-sets={sprop}"
            ),
            "a=control:video",
        ]
        if include_audio:
            lines.extend([
                "m=audio 0 RTP/AVP 97",
                "c=IN IP4 0.0.0.0",
                f"a=rtpmap:97 mpeg4-generic/{AUDIO_CLOCK}/1",
                (
                    "a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;"
                    f"sizelength=13;indexlength=3;indexdeltalength=3;config={AAC_CONFIG_HEX}"
                ),
                "a=control:audio",
            ])
        return "\r\n".join(lines) + "\r\n"


class RtpPacker:
    """Pack H.264 NAL units and AAC frames into RFC-compliant RTP packets."""

    def __init__(self, payload_type: int, ssrc: int) -> None:
        """Initialize the RTP packetizer for a single media track.

        Args:
            payload_type: 7-bit RTP payload type number.
            ssrc: 32-bit synchronization source identifier.
        """
        self.payload_type = payload_type
        self.ssrc = ssrc
        self.seq = 1

    def _make_packet(self, timestamp: int, marker: bool, payload: bytes) -> bytes:
        byte1 = (0x80 if marker else 0x00) | (self.payload_type & 0x7F)
        header = struct.pack(
            "!BBHII",
            0x80,
            byte1,
            self.seq & 0xFFFF,
            timestamp & 0xFFFFFFFF,
            self.ssrc & 0xFFFFFFFF,
        )
        self.seq = (self.seq + 1) & 0xFFFF
        return header + payload

    def pack_h264_au(self, nals: list[bytes], timestamp: int) -> list[bytes]:
        """Packetize an H.264 access unit using Single-NAL or FU-A packets.

        Args:
            nals: List of NAL units belonging to one access unit.
            timestamp: 90 kHz RTP presentation timestamp.

        Returns:
            Encoded RTP packets ready for TCP interleaving or UDP transmission.
        """
        packets: list[bytes] = []
        last_idx = len(nals) - 1
        for idx, nal in enumerate(nals):
            is_last_nal = idx == last_idx
            if len(nal) <= RTP_MTU:
                packets.append(self._make_packet(timestamp, is_last_nal, nal))
                continue
            nal_header = nal[0]
            fu_indicator = (nal_header & 0xE0) | 28
            nal_type = nal_header & 0x1F
            body = nal[1:]
            offset = 0
            total = len(body)
            while offset < total:
                chunk = body[offset : offset + RTP_MTU - 2]
                start_bit = 0x80 if offset == 0 else 0x00
                end_bit = 0x40 if offset + len(chunk) >= total else 0x00
                fu_header = start_bit | end_bit | nal_type
                marker = is_last_nal and (end_bit != 0)
                packets.append(
                    self._make_packet(
                        timestamp,
                        marker,
                        bytes([fu_indicator, fu_header]) + chunk,
                    )
                )
                offset += len(chunk)
        return packets

    def pack_aac_frame(self, raw_frame: bytes, timestamp: int) -> bytes:
        """Packetize one raw AAC frame using RFC 3640 AAC-hbr AU headers.

        Args:
            raw_frame: Raw AAC frame bytes (without ADTS header).
            timestamp: Audio clock RTP presentation timestamp.

        Returns:
            Single RTP packet containing the AU header and AAC payload.
        """
        au_header = struct.pack("!HH", 16, (len(raw_frame) << 3) & 0xFFFF)
        return self._make_packet(timestamp, True, au_header + raw_frame)

    def pack_truncated_aac_packet(self, timestamp: int) -> bytes:
        """Build a malformed RFC 3640 multi-AU packet to trigger reader failure.

        Args:
            timestamp: Audio clock RTP presentation timestamp.

        Returns:
            RTP packet whose declared AU sizes exceed the remaining payload bytes.
        """
        au_headers = struct.pack("!HHH", 32, 1000 << 3, 1000 << 3)
        return self._make_packet(timestamp, True, au_headers + b"\x00\x00\x00\x00")


class ScenarioState:
    """Thread-safe attempt counters scoped by ``(scenario, run_token)``."""

    def __init__(self) -> None:
        """Initialize an empty thread-safe attempt counter map."""
        self._lock = threading.Lock()
        self._counts: dict[tuple[str, str], int] = {}

    def increment(self, key: str, run_token: str) -> int:
        """Increment and return the 1-based attempt count for a test run.

        Args:
            key: Scenario identifier.
            run_token: Isolation token from the ``?run=`` query parameter.

        Returns:
            Updated 1-based attempt number.
        """
        with self._lock:
            k = (key, run_token)
            val = self._counts.get(k, 0) + 1
            self._counts[k] = val
            return val


def parse_scenario(url_str: str, default_wakeup: float) -> tuple[str, float, str]:
    """Extract scenario name, wake-up delay, and run token from an RTSP URL.

    Args:
        url_str: Incoming RTSP request URL.
        default_wakeup: Fallback wake-up pause in seconds when omitted from path.

    Returns:
        Tuple of ``(scenario_name, wakeup_delay_sec, run_token)``.
    """
    parsed = urlparse(url_str)
    path = parsed.path or "/healthy"
    for suffix in ("/video", "/audio"):
        if path.endswith(suffix):
            path = path[: -len(suffix)] or "/healthy"
            break
    qs = parse_qs(parsed.query)
    run_token = qs.get("run", ["default"])[0]
    match = WAKEUP_PATH_RE.match(path)
    if match:
        delay = float(match.group(1)) if match.group(1) else default_wakeup
        return "wakeup", delay, run_token
    name = path.strip("/").lower() or "healthy"
    return name, default_wakeup, run_token


class RtspClientSession(threading.Thread):
    """Handle a single RTSP TCP control connection and its RTP media loop."""

    def __init__(
        self,
        conn: socket.socket,
        addr: tuple[str, int],
        fixtures: MediaFixtures,
        state: ScenarioState,
        default_wakeup: float,
        verbose: bool,
    ) -> None:
        """Create a daemon thread managing one connected RTSP client.

        Args:
            conn: Accepted client TCP socket.
            addr: Remote ``(ip, port)`` tuple.
            fixtures: Shared media fixture container.
            state: Shared scenario attempt state.
            default_wakeup: Default wake-up silence duration in seconds.
            verbose: Whether verbose per-session logs are enabled.
        """
        super().__init__(daemon=True)
        self.conn = conn
        self.addr = addr
        self.fixtures = fixtures
        self.state = state
        self.default_wakeup = default_wakeup
        self.verbose = verbose
        self.send_lock = threading.Lock()
        self.stop_event = threading.Event()
        self.stream_thread: threading.Thread | None = None
        self.session_id = f"{int(time.time() * 1000) & 0xFFFFFF:06X}"
        self.tracks: dict[str, dict] = {}
        self.udp_sockets: list[socket.socket] = []
        self.scenario = "healthy"
        self.wakeup_delay = default_wakeup
        self.run_token = "default"
        self.base_url = ""

    def _log(self, msg: str, verbose_only: bool = False) -> None:
        log(msg, verbose_only=verbose_only, verbose=self.verbose)

    def run(self) -> None:
        """Read RTSP requests until TEARDOWN or disconnect, then clean up."""
        self.conn.settimeout(30.0)
        buf = b""
        try:
            while not self.stop_event.is_set():
                try:
                    chunk = self.conn.recv(4096)
                except TimeoutError:
                    continue
                if not chunk:
                    break
                buf += chunk
                while True:
                    # Skip interleaved RTCP/RTP frames sent by client (starts with '$')
                    if buf.startswith(b"$"):
                        if len(buf) < 4:
                            break
                        frame_len = struct.unpack("!H", buf[2:4])[0]
                        if len(buf) < 4 + frame_len:
                            break
                        buf = buf[4 + frame_len :]
                        continue
                    header_end = buf.find(b"\r\n\r\n")
                    if header_end == -1:
                        break
                    raw_req = buf[:header_end].decode("utf-8", errors="replace")
                    buf = buf[header_end + 4 :]
                    if not self._handle_request(raw_req):
                        return
        except OSError:
            pass
        finally:
            self.stop_event.set()
            if self.stream_thread and self.stream_thread.is_alive():
                self.stream_thread.join(timeout=1.0)
            for sock in self.udp_sockets:
                try:
                    sock.close()
                except OSError:
                    pass
            try:
                self.conn.close()
            except OSError:
                pass
            self._log(f"Closed session {self.session_id} ({self.scenario})", verbose_only=True)

    def _send_response(
        self,
        status: int,
        reason: str,
        cseq: str,
        headers: dict[str, str] | None = None,
        body: bytes = b"",
    ) -> None:
        lines = [f"RTSP/1.0 {status} {reason}", f"CSeq: {cseq}"]
        if headers:
            for k, v in headers.items():
                lines.append(f"{k}: {v}")
        if body:
            lines.append(f"Content-Length: {len(body)}")
        raw = ("\r\n".join(lines) + "\r\n\r\n").encode("utf-8") + body
        with self.send_lock:
            self.conn.sendall(raw)

    def _handle_request(self, raw_req: str) -> bool:
        lines = raw_req.split("\r\n")
        if not lines:
            return False
        parts = lines[0].split(" ")
        if len(parts) < 2:
            return False
        method, url = parts[0].upper(), parts[1]
        headers: dict[str, str] = {}
        for line in lines[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().lower()] = v.strip()
        cseq = headers.get("cseq", "1")
        parsed_scenario, parsed_wakeup, parsed_run = parse_scenario(
            url, self.default_wakeup
        )
        if method in ("OPTIONS", "DESCRIBE") or self.base_url == "":
            self.scenario = parsed_scenario
            self.wakeup_delay = parsed_wakeup
            if parsed_run != "default" or self.run_token == "default":
                self.run_token = parsed_run
        self._log(
            f"RTSP {method} {url} (scenario={self.scenario}, run={self.run_token})",
        )

        if method == "OPTIONS":
            self._send_response(
                200,
                "OK",
                cseq,
                {"Public": "OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN"},
            )
            return True

        if method == "DESCRIBE":
            return self._handle_describe(url, cseq)

        if method == "SETUP":
            return self._handle_setup(url, cseq, headers.get("transport", ""))

        if method == "PLAY":
            return self._handle_play(cseq)

        if method == "GET_PARAMETER":
            self._send_response(200, "OK", cseq, {"Session": self.session_id})
            return True

        if method == "TEARDOWN":
            self.stop_event.set()
            self._send_response(200, "OK", cseq, {"Session": self.session_id})
            return False

        self._send_response(501, "Not Implemented", cseq)
        return True

    def _handle_describe(self, url: str, cseq: str) -> bool:
        parsed = urlparse(url)
        clean_path = (parsed.path or "/healthy").rstrip("/")
        self.base_url = f"{parsed.scheme}://{parsed.netloc}{clean_path}"
        if self.scenario == "auth-401":
            self._send_response(
                401,
                "Unauthorized",
                cseq,
                {"WWW-Authenticate": 'Basic realm="PiPupChaos"'},
            )
            return True

        if self.scenario == "coldstart-404":
            attempt = self.state.increment("coldstart-404", self.run_token)
            if attempt <= 2:
                self._log(f"coldstart-404: returning 404 (attempt {attempt}/2)")
                self._send_response(404, "Not Found", cseq)
                return True
            self._log(f"coldstart-404: returning 200 OK (attempt {attempt})")

        sdp = self.fixtures.build_sdp(include_audio=True).encode("utf-8")
        self._send_response(
            200,
            "OK",
            cseq,
            {
                "Content-Type": "application/sdp",
                "Content-Base": self.base_url + "/",
            },
            body=sdp,
        )
        return True

    def _handle_setup(self, url: str, cseq: str, transport: str) -> bool:
        parsed = urlparse(url)
        track = "audio" if (parsed.path.endswith("/audio") or url.endswith("/audio")) else "video"
        is_tcp = "TCP" in transport.upper()

        if self.scenario == "reject-tcp-461" and is_tcp:
            self._log("reject-tcp-461: rejecting TCP SETUP with 461")
            self._send_response(461, "Unsupported Transport", cseq)
            return True

        if is_tcp:
            m = re.search(r"interleaved=(\d+)-(\d+)", transport, re.IGNORECASE)
            rtp_ch = int(m.group(1)) if m else (0 if track == "video" else 2)
            rtcp_ch = int(m.group(2)) if m else rtp_ch + 1
            self.tracks[track] = {
                "mode": "tcp",
                "rtp_channel": rtp_ch,
                "rtcp_channel": rtcp_ch,
            }
            resp_transport = f"RTP/AVP/TCP;unicast;interleaved={rtp_ch}-{rtcp_ch}"
        else:
            m = re.search(r"client_port=(\d+)-(\d+)", transport, re.IGNORECASE)
            if not m:
                self._send_response(461, "Unsupported Transport", cseq)
                return True
            client_rtp = int(m.group(1))
            client_rtcp = int(m.group(2))
            udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            udp_sock.bind(("0.0.0.0", 0))
            server_rtp = udp_sock.getsockname()[1]
            self.udp_sockets.append(udp_sock)
            self.tracks[track] = {
                "mode": "udp",
                "socket": udp_sock,
                "peer": (self.addr[0], client_rtp),
            }
            resp_transport = (
                f"RTP/AVP;unicast;client_port={client_rtp}-{client_rtcp};"
                f"server_port={server_rtp}-{server_rtp + 1}"
            )

        self._send_response(
            200,
            "OK",
            cseq,
            {
                "Transport": resp_transport,
                "Session": f"{self.session_id};timeout=60",
            },
        )
        return True

    def _handle_play(self, cseq: str) -> bool:
        self._send_response(
            200,
            "OK",
            cseq,
            {
                "Session": self.session_id,
                "Range": "npt=0.000-",
            },
        )
        if self.stream_thread is None:
            self.stream_thread = threading.Thread(target=self._stream_loop, daemon=True)
            self.stream_thread.start()
        return True

    def _send_rtp(self, track: str, packet: bytes) -> None:
        info = self.tracks.get(track)
        if not info:
            return
        if info["mode"] == "tcp":
            frame = b"$" + struct.pack("!BH", info["rtp_channel"], len(packet)) + packet
            with self.send_lock:
                self.conn.sendall(frame)
        else:
            info["socket"].sendto(packet, info["peer"])

    def _sleep_interruptible(self, duration: float) -> bool:
        deadline = time.monotonic() + duration
        while not self.stop_event.is_set():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return True
            time.sleep(min(0.1, remaining))
        return False

    def _stream_loop(self) -> None:
        try:
            if self.scenario == "blackhole-rtp":
                self._log("blackhole-rtp: PLAY acknowledged, suppressing all RTP packets")
                while not self.stop_event.is_set():
                    time.sleep(0.2)
                return

            has_video = "video" in self.tracks
            has_audio = "audio" in self.tracks
            video_packer = RtpPacker(96, 0x11223344)
            audio_packer = RtpPacker(97, 0x55667788)
            video_ts = 0
            audio_ts = 0

            if self.scenario == "wakeup":
                self._log(
                    f"wakeup: sending 1 pre-roll IDR still, then pausing {self.wakeup_delay:.1f}s",
                )
                if has_video:
                    for pkt in video_packer.pack_h264_au(self.fixtures.preroll_unit, video_ts):
                        self._send_rtp("video", pkt)
                if has_audio:
                    self._send_rtp(
                        "audio",
                        audio_packer.pack_aac_frame(self.fixtures.aac_frames[0], audio_ts),
                    )
                if not self._sleep_interruptible(self.wakeup_delay):
                    return
                self._log("wakeup: pause finished, starting live H.264 stream")
                video_ts += int(self.wakeup_delay * VIDEO_CLOCK)
                audio_ts += int(self.wakeup_delay * AUDIO_CLOCK)

            audio_eof_should_drop = self.scenario == "audio-eof" and has_audio
            midstream_should_drop = (
                self.scenario == "midstream-eof"
                and self.state.increment("midstream-eof", self.run_token) == 1
            )
            stream_start = time.monotonic()
            frame_idx = 0
            audio_idx = 0
            next_video_at = stream_start
            next_audio_at = stream_start
            audio_step_sec = AUDIO_SAMPLES_PER_FRAME / float(AUDIO_CLOCK)
            video_step_sec = 1.0 / float(VIDEO_FPS)

            while not self.stop_event.is_set():
                now = time.monotonic()
                elapsed = now - stream_start

                if audio_eof_should_drop and elapsed >= 1.5:
                    self._log(
                        "audio-eof: injecting malformed AAC RTP packet on audio-enabled session",
                    )
                    self._send_rtp("audio", audio_packer.pack_truncated_aac_packet(audio_ts))
                    return

                if midstream_should_drop and elapsed >= 2.5:
                    self._log("midstream-eof: dropping TCP connection after 2.5s")
                    self._force_eof()
                    return

                if has_video and now >= next_video_at:
                    au = self.fixtures.live_units[frame_idx % len(self.fixtures.live_units)]
                    for pkt in video_packer.pack_h264_au(au, video_ts):
                        self._send_rtp("video", pkt)
                    video_ts = (video_ts + VIDEO_TS_STEP) & 0xFFFFFFFF
                    frame_idx += 1
                    next_video_at += video_step_sec

                if has_audio and now >= next_audio_at:
                    raw_aac = self.fixtures.aac_frames[audio_idx % len(self.fixtures.aac_frames)]
                    self._send_rtp("audio", audio_packer.pack_aac_frame(raw_aac, audio_ts))
                    audio_ts = (audio_ts + AUDIO_SAMPLES_PER_FRAME) & 0xFFFFFFFF
                    audio_idx += 1
                    next_audio_at += audio_step_sec

                next_wake = min(
                    next_video_at if has_video else now + 0.05,
                    next_audio_at if has_audio else now + 0.05,
                )
                sleep_for = max(0.002, min(0.05, next_wake - time.monotonic()))
                time.sleep(sleep_for)
        except OSError:
            pass

    def _force_eof(self) -> None:
        self.stop_event.set()
        try:
            self.conn.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.conn.close()
        except OSError:
            pass


def main() -> int:
    """Parse CLI arguments and run the RTSP chaos server event loop.

    Returns:
        Process exit code (0 on clean shutdown).
    """
    parser = argparse.ArgumentParser(description="PiPup RTSP Chaos Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument(
        "--port",
        type=int,
        default=DEFAULT_PORT,
        help=f"RTSP TCP port (default: {DEFAULT_PORT})",
    )
    parser.add_argument(
        "--wakeup-delay",
        type=float,
        default=12.0,
        help="Default wake-up pause in seconds for /wakeup (default: 12.0)",
    )
    parser.add_argument(
        "--cache-dir",
        default=DEFAULT_CACHE_DIR,
        help=f"Directory for cached ffmpeg fixtures (default: {DEFAULT_CACHE_DIR})",
    )
    parser.add_argument("-v", "--verbose", action="store_true", help="Verbose logging")
    args = parser.parse_args()

    fixtures = MediaFixtures(args.cache_dir)
    state = ScenarioState()

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((args.host, args.port))
    server.listen(16)
    server.settimeout(0.5)

    shutdown = threading.Event()

    def handle_signal(_signum: int, _frame: object) -> None:
        shutdown.set()

    signal.signal(signal.SIGINT, handle_signal)
    signal.signal(signal.SIGTERM, handle_signal)

    scenarios_label = (
        "{healthy,wakeup-12s,coldstart-404,audio-eof,"
        "reject-tcp-461,midstream-eof,blackhole-rtp,auth-401}"
    )
    log(
        f"RTSP Chaos Server listening on rtsp://{args.host}:{args.port}/{scenarios_label}",
        False,
        args.verbose,
    )

    try:
        while not shutdown.is_set():
            try:
                conn, addr = server.accept()
            except TimeoutError:
                continue
            session = RtspClientSession(
                conn=conn,
                addr=addr,
                fixtures=fixtures,
                state=state,
                default_wakeup=args.wakeup_delay,
                verbose=args.verbose,
            )
            session.start()
    finally:
        server.close()
        log("RTSP Chaos Server stopped.", False, args.verbose)
    return 0


if __name__ == "__main__":
    sys.exit(main())
