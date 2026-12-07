#!/usr/bin/env python3
"""MalekPlayer Ultra Share desktop companion (protocol v1).

Requires Python 3.10+ and: pip install -r requirements.txt
The pairing secret is used only in memory and is never written to disk.
"""
from __future__ import annotations

import argparse
import getpass
import hashlib
import hmac
import ipaddress
import ipaddress
import mimetypes
import re
import os
import secrets
import socket
import struct
import sys
import threading
import time
import unicodedata
from pathlib import Path
from urllib.parse import quote, unquote_plus

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = 0x4D505531
VERSION = 1
DEFAULT_PORT = 38741
DISCOVERY_PORT = 38742
CHUNK_BYTES = 256 * 1024
MAX_FILE_BYTES = 100 * 1024 * 1024 * 1024
GCM_TAG_BYTES = 16
PROBE = b"MPULTRA_DISCOVER|1"
PROBE_V2 = b"MPULTRA_DISCOVER|2"
OFFER_PREFIX = "MPULTRA_OFFER|1|"


def get_secret(value: str | None) -> str:
    raw = value or getpass.getpass("Pairing code: ")
    is_pin = len(raw) == 9 and raw.isascii() and raw.isdigit()
    is_legacy_key = len(raw) == 64 and all(
        ch in "0123456789abcdefABCDEF" for ch in raw
    )
    if not (is_pin or is_legacy_key):
        raise ValueError("Pairing code must be 9 digits (or a legacy 64-character hex key).")
    return raw


def derive_pairing_key(secret: str, challenge: bytes) -> bytes:
    """Match Android's PBKDF2 PIN derivation; retain legacy hex-key support."""
    if len(secret) == 9 and secret.isascii() and secret.isdigit():
        return hashlib.pbkdf2_hmac(
            "sha256", secret.encode("ascii"), challenge[:16], 210_000, dklen=32
        )
    if len(secret) == 64 and all(ch in "0123456789abcdefABCDEF" for ch in secret):
        return bytes.fromhex(secret)
    raise ValueError("Invalid Ultra Share pairing code.")


def is_lan_ipv4(value: str) -> bool:
    try:
        address = ipaddress.ip_address(value)
        return (
            isinstance(address, ipaddress.IPv4Address)
            and not (address.is_loopback or address.is_multicast or address.is_unspecified)
            and (address.is_private or address.is_link_local)
        )
    except ValueError:
        return False


def private_ipv4(host: str) -> str:
    if not is_lan_ipv4(host):
        raise ValueError("Use the receiver's private IPv4 address on the same LAN.")
    return str(ipaddress.ip_address(host))


MEDIA_EXTENSIONS = {
    ".mp4", ".m4v", ".mkv", ".mov", ".webm", ".avi", ".3gp", ".3g2", ".mpg", ".mpeg",
    ".ts", ".mts", ".m2ts", ".wmv", ".flv", ".ogv",
    ".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus", ".wma", ".amr",
    ".aiff", ".aif", ".mid", ".midi",
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".heif", ".avif", ".tif", ".tiff",
}
BLOCKED_EXTENSIONS = {
    ".apk", ".aab", ".dex", ".jar", ".exe", ".msi", ".bat", ".cmd", ".sh",
    ".pdf", ".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".xz", ".svg",
}


def is_supported_media_mime(value: str) -> bool:
    """Accept video/audio/raster-image MIME families only."""
    if not isinstance(value, str) or not 3 <= len(value) <= 160:
        return False
    token = r"[A-Za-z0-9!#$&^_.+-]+"
    if re.fullmatch(token + "/" + token, value) is None:
        return False
    category = value.lower().split("/", 1)[0]
    return category in {"video", "audio", "image"} and value.lower() != "image/svg+xml"


def is_allowed_share_file(filename: str, mime: str) -> bool:
    """Mirror Android V2: allow ordinary opaque files except blocked formats."""
    extension = Path(filename).suffix.lower()
    if extension in BLOCKED_EXTENSIONS:
        return False
    value = mime.strip().lower()
    token = r"[A-Za-z0-9!#$&^_.+-]+"
    return bool(
        3 <= len(value) <= 160
        and re.fullmatch(token + "/" + token, value)
        and value not in {"application/pdf", "application/vnd.android.package-archive"}
        and value != "image/svg+xml"
    )

def recv_exact(sock: socket.socket, length: int) -> bytes:
    data = bytearray()
    while len(data) < length:
        block = sock.recv(length - len(data))
        if not block:
            raise ConnectionError("The other device closed the connection.")
        data.extend(block)
    return bytes(data)


def derive_key(secret: bytes, challenge: bytes, direction: str) -> bytes:
    label = f"MalekPlayer Ultra Share v1/{direction}".encode("utf-8")
    return hmac.new(secret, challenge + label, hashlib.sha256).digest()


def make_nonce(prefix: bytes, sequence: int) -> bytes:
    if len(prefix) != 4 or sequence < 0:
        raise ValueError("Invalid encrypted-frame nonce.")
    return prefix + struct.pack(">Q", sequence)


def write_frame(sock: socket.socket, key: bytes, prefix: bytes,
                sequence: int, plaintext: bytes) -> None:
    encrypted = AESGCM(key).encrypt(make_nonce(prefix, sequence), plaintext, None)
    sock.sendall(struct.pack(">I", len(encrypted)) + encrypted)


def read_frame(sock: socket.socket, key: bytes, prefix: bytes,
               sequence: int, maximum_plain: int) -> bytes:
    encrypted_size = struct.unpack(">I", recv_exact(sock, 4))[0]
    if encrypted_size < GCM_TAG_BYTES or encrypted_size > maximum_plain + GCM_TAG_BYTES:
        raise ValueError("The received encrypted frame has an invalid size.")
    encrypted = recv_exact(sock, encrypted_size)
    plaintext = AESGCM(key).decrypt(make_nonce(prefix, sequence), encrypted, None)
    if len(plaintext) > maximum_plain:
        raise ValueError("The decrypted frame exceeds the protocol limit.")
    return plaintext


def encode_text(value: str, maximum: int) -> bytes:
    encoded = value.encode("utf-8")
    if len(encoded) > maximum:
        raise ValueError("Text field exceeds the protocol limit.")
    return struct.pack(">H", len(encoded)) + encoded


def read_text(data: bytes, offset: int, maximum: int) -> tuple[str, int]:
    if offset + 2 > len(data):
        raise ValueError("Incomplete text field.")
    length = struct.unpack_from(">H", data, offset)[0]
    offset += 2
    if length > maximum or offset + length > len(data):
        raise ValueError("Invalid text field length.")
    return data[offset:offset + length].decode("utf-8"), offset + length


def safe_name(raw: str) -> str:
    name = raw.replace("\\", "/").split("/")[-1]
    name = "".join(
        ch for ch in name
        if not (ord(ch) < 32 or 127 <= ord(ch) <= 159)
        and unicodedata.category(ch) != "Cf"
        and ch not in ':*?"<>|'
    ).strip(" .")
    while len(name.encode("utf-8")) > 180:
        name = name[:-1]
    name = name.strip(" .")
    if not name or name in {".", ".."}:
        raise ValueError("The file name is not valid.")
    reserved = {"CON", "PRN", "AUX", "NUL"} | {f"COM{i}" for i in range(1, 10)} | {f"LPT{i}" for i in range(1, 10)}
    if name.split(".", 1)[0].upper() in reserved:
        name = "_" + name
    return name


def parse_metadata(data: bytes) -> tuple[str, int, str, bytes]:
    if len(data) < 2 or struct.unpack_from(">H", data, 0)[0] != VERSION:
        raise ValueError("Unsupported Ultra Share protocol version.")
    name, offset = read_text(data, 2, 768)
    if offset + 8 > len(data):
        raise ValueError("Incomplete file metadata.")
    size = struct.unpack_from(">q", data, offset)[0]
    offset += 8
    mime, offset = read_text(data, offset, 192)
    if not is_allowed_share_file(name, mime):
        raise ValueError("Only video, audio and image media can be shared.")
    if offset + 32 != len(data):
        raise ValueError("Invalid file digest metadata.")
    digest = data[offset:offset + 32]
    if size < 0 or size > MAX_FILE_BYTES:
        raise ValueError("The file size is outside the supported range.")
    return safe_name(name), size, mime[:160], digest


def build_transfer_id(filename: str, size: int, digest: bytes) -> str:
    name_bytes = safe_name(filename).encode("utf-8")
    if size < 0 or len(digest) != 32:
        raise ValueError("Invalid transfer identity.")
    identity = (
        struct.pack(">I", len(name_bytes))
        + name_bytes
        + struct.pack(">q", size)
        + digest
    )
    return hashlib.sha256(identity).digest()[:12].hex()


def hash_file(path: Path) -> bytes:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while True:
            block = stream.read(CHUNK_BYTES)
            if not block:
                break
            digest.update(block)
    return digest.digest()


def find_completed_receipt(
    directory: Path, transfer_id: str, size: int, digest: bytes
) -> Path | None:
    receipt = directory / f".ultrashare-{transfer_id}.received"
    if not receipt.is_file():
        return None
    try:
        receipt_size, receipt_digest, receipt_name = receipt.read_text("utf-8").split(":", 2)
        candidate = directory / safe_name(receipt_name)
        if (
            int(receipt_size) == size
            and receipt_digest == digest.hex()
            and candidate.is_file()
            and candidate.stat().st_size == size
            and hmac.compare_digest(hash_file(candidate), digest)
        ):
            return candidate
    except (OSError, ValueError):
        pass
    receipt.unlink(missing_ok=True)
    return None


def read_resume_marker(marker: Path) -> str | None:
    """Treat unreadable resume metadata as stale, untrusted state."""
    if not marker.is_file():
        return None
    try:
        return marker.read_text(encoding="utf-8")
    except OSError:
        return None


def unique_destination(directory: Path, filename: str) -> Path:
    original = directory / filename
    if not original.exists():
        return original
    suffix = Path(filename).suffix
    stem = filename[:-len(suffix)] if suffix else filename
    for index in range(1, 10_000):
        candidate = directory / f"{stem} ({index}){suffix}"
        if not candidate.exists():
            return candidate
    raise OSError("Could not create a unique destination filename.")


def send_once(host: str, port: int, secret: str, source: Path,
              prepared_digest: bytes | None = None) -> None:
    size = source.stat().st_size
    if size < 0 or size > MAX_FILE_BYTES:
        raise ValueError("The file size is outside the supported range.")
    filename = safe_name(source.name)
    mime = mimetypes.guess_type(filename)[0] or "application/octet-stream"
    if not is_allowed_share_file(filename, mime):
        raise ValueError("APK and PDF files cannot be shared.")
    file_digest = prepared_digest if prepared_digest is not None else hash_file(source)
    if len(file_digest) != 32:
        raise ValueError("Invalid source SHA-256 digest.")

    with socket.create_connection((host, port), timeout=20) as sock:
        sock.settimeout(20)
        if struct.unpack(">I", recv_exact(sock, 4))[0] != MAGIC:
            raise ValueError("The destination is not a MalekPlayer Ultra Share receiver.")
        challenge = recv_exact(sock, 32)
        pairing_key = derive_pairing_key(secret, challenge)
        proof = hmac.new(pairing_key, challenge, hashlib.sha256).digest()
        sock.sendall(proof)
        if recv_exact(sock, 1) != b"\x01":
            raise PermissionError("The receiver rejected the pairing code.")
        nonce_prefix = recv_exact(sock, 4)
        send_key = derive_key(pairing_key, challenge, "client-to-server")
        receive_key = derive_key(pairing_key, challenge, "server-to-client")

        metadata = (
            struct.pack(">H", VERSION)
            + encode_text(filename, 768)
            + struct.pack(">q", size)
            + encode_text(mime[:160], 192)
            + file_digest
        )
        write_frame(sock, send_key, nonce_prefix, 0, metadata)
        offset_data = read_frame(sock, receive_key, nonce_prefix, 0, 64)
        if len(offset_data) != 8:
            raise ValueError("The receiver returned an invalid resume offset.")
        offset = struct.unpack(">q", offset_data)[0]
        if offset < 0 or offset > size:
            raise ValueError("The receiver returned an invalid resume offset.")

        transferred = offset
        sequence = 1
        started = time.monotonic()
        with source.open("rb") as stream:
            stream.seek(offset)
            while transferred < size:
                wanted = min(CHUNK_BYTES, size - transferred)
                block = stream.read(wanted)
                if not block:
                    raise OSError("The source file ended before the expected size.")
                write_frame(sock, send_key, nonce_prefix, sequence, block)
                sequence += 1
                transferred += len(block)
                elapsed = max(time.monotonic() - started, 0.001)
                rate = (transferred - offset) / elapsed
                print(
                    f"\r{filename}: {transferred * 100 / max(size, 1):5.1f}%  "
                    f"{transferred:,}/{size:,} bytes  {rate / 1024 / 1024:.2f} MB/s",
                    end="",
                    flush=True,
                )
            if stream.read(1):
                raise OSError("The source file changed while it was being sent.")
        write_frame(sock, send_key, nonce_prefix, sequence, b"")
        acknowledgement = read_frame(sock, receive_key, nonce_prefix, 1, 1024)
        if len(acknowledgement) < 3:
            raise ValueError("The receiver returned an invalid acknowledgement.")
        accepted = acknowledgement[0] == 1
        message, end = read_text(acknowledgement, 1, 512)
        if end != len(acknowledgement):
            raise ValueError("The receiver returned malformed acknowledgement data.")
        if not accepted:
            raise OSError(message or "The receiver could not verify the file.")
        print(f"\nSent and verified: {filename}")


def send_file(host: str, port: int, secret: str, source: Path) -> None:
    host = private_ipv4(host)
    if not source.is_file():
        raise FileNotFoundError(source)
    prepared_digest = hash_file(source)
    for attempt in range(3):
        try:
            send_once(host, port, secret, source, prepared_digest)
            return
        # Retry transport interruptions only; authentication and local file errors are permanent.
        except (TimeoutError, ConnectionError) as exc:
            if attempt == 2:
                raise
            print(f"\nConnection interrupted ({exc}); retrying {attempt + 1}/2...")
            time.sleep(attempt + 1)


def send_files(host: str, port: int, secret: str, sources: list[Path]) -> None:
    """Send a user-selected batch in order, validating every source before connecting."""
    if not sources:
        raise ValueError("Select at least one file to send.")
    missing = [source for source in sources if not source.is_file()]
    if missing:
        raise FileNotFoundError("One or more selected files do not exist: " +
                                ", ".join(str(path) for path in missing))
    unsupported = [
        source for source in sources
        if not is_allowed_share_file(
            source.name, mimetypes.guess_type(source.name)[0] or "application/octet-stream"
        )
    ]
    if unsupported:
        raise ValueError("APK and PDF files cannot be shared: " +
                         ", ".join(source.name for source in unsupported))
    for index, source in enumerate(sources, start=1):
        print(f"\n[{index}/{len(sources)}] Sending {source.name}")
        send_file(host, port, secret, source)


_AUTH_FAILURES: dict[str, tuple[int, float]] = {}
_AUTH_MAX_FAILURES = 5
_AUTH_COOLDOWN_SECONDS = 60.0


def receive_one(port: int, secret: str, directory: Path) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("0.0.0.0", port))
        server.listen(1)
        server.settimeout(1)
        print(f"Waiting for a MalekPlayer device on TCP port {port}...")
        while True:
            try:
                connection, address = server.accept()
                break
            except socket.timeout:
                continue

    with connection:
        peer_host = address[0]
        failures, cooldown_until = _AUTH_FAILURES.get(peer_host, (0, 0.0))
        if time.monotonic() < cooldown_until:
            raise PermissionError("This device is temporarily rate-limited after failed pairing attempts.")
        if not is_lan_ipv4(peer_host):
            raise PermissionError("Rejected a connection outside the private LAN.")
        connection.settimeout(20)
        connection.sendall(struct.pack(">I", MAGIC))
        challenge = secrets.token_bytes(32)
        connection.sendall(challenge)
        supplied = recv_exact(connection, 32)
        pairing_key = derive_pairing_key(secret, challenge)
        authenticated = hmac.compare_digest(
            supplied, hmac.new(pairing_key, challenge, hashlib.sha256).digest()
        )
        connection.sendall(b"\x01" if authenticated else b"\x00")
        if not authenticated:
            failures += 1
            cooldown = time.monotonic() + _AUTH_COOLDOWN_SECONDS if failures >= _AUTH_MAX_FAILURES else 0.0
            _AUTH_FAILURES[peer_host] = (failures, cooldown)
            raise PermissionError("Pairing authentication failed.")
        _AUTH_FAILURES.pop(peer_host, None)
        nonce_prefix = secrets.token_bytes(4)
        connection.sendall(nonce_prefix)
        receive_key = derive_key(pairing_key, challenge, "client-to-server")
        send_key = derive_key(pairing_key, challenge, "server-to-client")

        metadata = read_frame(connection, receive_key, nonce_prefix, 0, 1024)
        filename, size, _mime, expected_digest = parse_metadata(metadata)
        transfer_id = build_transfer_id(filename, size, expected_digest)
        partial = directory / f".ultrashare-{transfer_id}.part"
        marker = directory / f".ultrashare-{transfer_id}.meta"
        receipt = directory / f".ultrashare-{transfer_id}.received"
        expected_marker = f"{size}:{expected_digest.hex()}"
        # If the previous acknowledgement was lost, confirm the already verified
        # destination instead of creating a second copy of the same file.
        completed = find_completed_receipt(directory, transfer_id, size, expected_digest)
        if completed is not None:
            write_frame(connection, send_key, nonce_prefix, 0, struct.pack(">q", size))
            end = read_frame(connection, receive_key, nonce_prefix, 1, 64)
            if end:
                raise ValueError("Invalid end-of-transfer frame.")
            acknowledgement = b"\x01" + encode_text("File already received and verified.", 512)
            write_frame(connection, send_key, nonce_prefix, 1, acknowledgement)
            print(f"\nAlready received and verified: {completed}")
            return completed

        if read_resume_marker(marker) != expected_marker:
            # An unreadable or damaged sidecar must not trap the receiver in a
            # permanent retry loop. Discard the untrusted partial and rebuild it.
            partial.unlink(missing_ok=True)
            marker.unlink(missing_ok=True)
            temporary_marker = directory / f".ultrashare-{transfer_id}.meta.tmp"
            temporary_marker.write_text(expected_marker, encoding="utf-8")
            temporary_marker.replace(marker)
        if partial.exists() and partial.stat().st_size > size:
            partial.unlink()

        # A connection can drop after the final data block but before its receipt.
        # Reuse a full-sized partial only when its complete SHA-256 still matches.
        if partial.is_file() and partial.stat().st_size == size:
            if not hmac.compare_digest(hash_file(partial), expected_digest):
                partial.unlink()

        offset = partial.stat().st_size if partial.is_file() else 0
        write_frame(connection, send_key, nonce_prefix, 0, struct.pack(">q", offset))

        transferred = offset
        sequence = 1
        with partial.open("ab") as output:
            try:
                while transferred < size:
                    block = read_frame(connection, receive_key, nonce_prefix, sequence, CHUNK_BYTES)
                    sequence += 1
                    if not block or len(block) > size - transferred:
                        raise ValueError("Received a data block with an invalid size.")
                    output.write(block)
                    transferred += len(block)
                    print(f"\rReceiving {filename}: {transferred * 100 / max(size, 1):5.1f}%", end="", flush=True)
                end = read_frame(connection, receive_key, nonce_prefix, sequence, 64)
                if end:
                    raise ValueError("Invalid end-of-transfer frame.")
            finally:
                # Keep the resume offset durable even when the socket drops mid-file.
                # Sync once per attempt, not once per chunk, to preserve throughput.
                output.flush()
                os.fsync(output.fileno())

        actual_digest = hash_file(partial)
        verified = partial.stat().st_size == size and hmac.compare_digest(expected_digest, actual_digest)
        message = "File integrity verified." if verified else "File integrity verification failed."
        final_path: Path | None = None
        if verified:
            final_path = unique_destination(directory, filename)
            receipt_temp = directory / f".ultrashare-{transfer_id}.received.tmp"
            receipt_content = f"{size}:{expected_digest.hex()}:{final_path.name}"
            with receipt_temp.open("w", encoding="utf-8") as receipt_stream:
                receipt_stream.write(receipt_content)
                receipt_stream.flush()
                os.fsync(receipt_stream.fileno())
            receipt_temp.replace(receipt)
            try:
                partial.replace(final_path)
            except OSError:
                receipt.unlink(missing_ok=True)
                raise
            marker.unlink(missing_ok=True)
        else:
            partial.unlink(missing_ok=True)
            marker.unlink(missing_ok=True)
        acknowledgement = (b"\x01" if verified else b"\x00") + encode_text(message, 512)
        write_frame(connection, send_key, nonce_prefix, 1, acknowledgement)
        if not verified:
            raise OSError(message)
        print(f"\nReceived and verified: {final_path}")
        return final_path


def encode_v2_discovery_offer(host: str, v2_port: int, device_name: str,
                              peer_id: str | None = None) -> bytes:
    if not is_lan_ipv4(host) or not 1 <= v2_port <= 65535:
        raise ValueError("Invalid V2 discovery endpoint.")
    identity = peer_id or secrets.token_hex(16)
    if len(identity) != 32 or any(ch not in "0123456789abcdefABCDEF" for ch in identity):
        raise ValueError("Invalid V2 discovery peer identity.")
    name = str(device_name).strip()[:64] or "MalekPlayer Desktop"
    # UltraShareNegotiation.kt: MPULTRA_OFFER|2|peerId|name|count|transport,host,port,connected,reachable,priority
    fields = ("MPULTRA_OFFER", "2", quote(identity, safe=""), quote(name, safe=""), "1",
              f"WLAN,{quote(host, safe='')},{v2_port},1,1,0")
    return "|".join(fields).encode("utf-8")


def discovery_responder(port: int, transfer_port: int, device_name: str,
                        v2_transfer_port: int | None = None) -> None:
    response = f"{OFFER_PREFIX}{transfer_port}|{device_name[:64]}".encode("utf-8")
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("0.0.0.0", port))
        stable_peer_id = secrets.token_hex(16)
        while True:
            data, address = sock.recvfrom(512)
            if not is_lan_ipv4(address[0]):
                continue
            if data == PROBE:
                sock.sendto(response, address)
            elif data == PROBE_V2 and v2_transfer_port is not None:
                sock.sendto(encode_v2_discovery_offer(
                    address[0], v2_transfer_port, device_name, stable_peer_id
                ), address)


def decode_v2_discovery_offer(payload: bytes | str, source_host: str) -> tuple[str, int, str] | None:
    """Decode an Android V2 offer, using the datagram source as the peer host."""
    if not is_lan_ipv4(source_host):
        return None
    try:
        message = payload.decode("utf-8") if isinstance(payload, bytes) else payload
        fields = message.split("|")
        if len(fields) < 5 or fields[0] != "MPULTRA_OFFER" or fields[1] != "2":
            return None
        peer_id = unquote_plus(fields[2])
        name = unquote_plus(fields[3]).strip()[:64]
        count = int(fields[4])
        if not peer_id or len(peer_id) > 96 or not name or not 0 <= count <= 8 or len(fields) != 5 + count:
            return None
        routes = []
        for encoded in fields[5:]:
            parts = encoded.split(",")
            if len(parts) != 6 or parts[3] not in {"0", "1"} or parts[4] not in {"0", "1"}:
                continue
            transport, advertised_host, port_text, connected, reachable, priority_text = parts
            host = unquote_plus(advertised_host)
            number = int(port_text)
            priority = int(priority_text)
            if host != source_host or not 1 <= number <= 65535:
                continue
            if connected != "1" or reachable != "1":
                continue
            rank = {"WLAN": 0, "HOTSPOT": 1, "WIFI_DIRECT": 2}.get(transport, 9)
            routes.append((rank, -priority, number))
        selected_port = sorted(routes)[0][2] if routes else 38742
        return source_host, selected_port, name
    except (UnicodeDecodeError, ValueError, IndexError):
        return None


def discover_devices(timeout: float, port: int) -> list[tuple[str, int, str]]:
    found: dict[str, tuple[str, int, str]] = {}
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("0.0.0.0", 0))
        sock.settimeout(0.5)
        targets = {"255.255.255.255"}
        try:
            import psutil
            for addresses in psutil.net_if_addrs().values():
                for item in addresses:
                    if item.family == socket.AF_INET and item.address and item.netmask:
                        try:
                            network = ipaddress.IPv4Network(f"{item.address}/{item.netmask}", strict=False)
                            if not network.is_loopback and not network.is_link_local and network.prefixlen < 31:
                                targets.add(str(network.broadcast_address))
                        except (ipaddress.AddressValueError, ipaddress.NetmaskValueError):
                            continue
        except ImportError:
            pass
        for target in targets:
            try:
                sock.sendto(PROBE_V2, (target, port))
                sock.sendto(PROBE, (target, port))
            except OSError: continue
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data, address = sock.recvfrom(512)
            except socket.timeout:
                continue
            if not is_lan_ipv4(address[0]):
                continue
            v2_offer = decode_v2_discovery_offer(data, address[0])
            if v2_offer is not None:
                found[address[0]] = v2_offer
                continue
            try:
                prefix, version, remote_port, name = data.decode("utf-8").split("|", 3)
                if prefix == "MPULTRA_OFFER" and version == "1":
                    number = int(remote_port)
                    if 1 <= number <= 65535:
                        found[address[0]] = (address[0], number, name[:64])
            except (UnicodeDecodeError, ValueError):
                continue
    return list(found.values())


def main() -> int:
    parser = argparse.ArgumentParser(description="MalekPlayer Ultra Share desktop companion")
    sub = parser.add_subparsers(dest="command", required=True)

    receive = sub.add_parser("receive", help="Receive files from Android or another desktop")
    receive.add_argument("--secret", help="9-digit pairing code (legacy 64-character hex key also accepted; prompted if omitted)")
    receive.add_argument("--output", type=Path, default=Path("Received"))
    receive.add_argument("--port", type=int, default=DEFAULT_PORT)
    receive.add_argument("--v2-port", type=int, default=38742,
                         help="TCP port for Ultra Share V2 batch reception")
    receive.add_argument("--control-port", type=int, default=38744,
                         help="TCP port for the authenticated MPC2 approval channel")
    receive.add_argument("--discovery-port", type=int, default=DISCOVERY_PORT)
    receive.add_argument("--name", default=socket.gethostname())
    receive.add_argument("--auto-approve", action="store_true",
                         help="Automatically approve incoming phones authenticated with the pairing PIN")

    send_v2 = sub.add_parser("send-v2", help="Send a V2 batch after Android control-channel approval")
    send_v2.add_argument("--secret", help="9-digit pairing code; prompted if omitted")
    send_v2.add_argument("--host", required=True, help="Receiver's private IPv4 address")
    send_v2.add_argument("--file", required=True, type=Path, nargs="+", metavar="FILE")
    send_v2.add_argument("--port", type=int, default=38742, help="V2 data port")
    send_v2.add_argument("--control-port", type=int, default=38744, help="MPC2 control port")

    send = sub.add_parser("send", help="Send a file to an Android or desktop receiver")
    send.add_argument("--secret", help="9-digit pairing code (legacy 64-character hex key also accepted; prompted if omitted)")
    send.add_argument("--host", required=True, help="Receiver's private IPv4 address")
    send.add_argument("--file", required=True, type=Path, nargs="+", metavar="FILE")
    send.add_argument("--port", type=int, default=DEFAULT_PORT)

    discover = sub.add_parser("discover", help="Find MalekPlayer receivers on the local network")
    discover.add_argument("--timeout", type=float, default=5.0)
    discover.add_argument("--port", type=int, default=DISCOVERY_PORT)

    args = parser.parse_args()
    try:
        if args.command == "discover":
            for host, port, name in discover_devices(args.timeout, args.port):
                print(f"{name}: {host}:{port}")
            return 0

        secret = get_secret(args.secret)
        if args.command == "send":
            send_files(args.host, args.port, secret, args.file)
            return 0
        if args.command == "send-v2":
            if not (1 <= args.port <= 65535 and 1 <= args.control_port <= 65535):
                raise ValueError("V2 data and control ports must be between 1 and 65535.")
            if args.port == args.control_port:
                raise ValueError("V2 data and control ports must be different.")
            from ultra_share_v2 import connect_control_session, send_batch_v2
            with connect_control_session(args.host, args.control_port, secret) as control:
                results = send_batch_v2(args.host, args.port, secret, args.file)
                if control.error:
                    raise ConnectionError(f"Control channel was lost: {control.error}")
            completed = sum(item["status"] == 2 for item in results)
            print(f"V2 batch result: {completed}/{len(results)} files verified.")
            return 0 if completed == len(results) else 2

        if not (1 <= args.port <= 65535 and 1 <= args.v2_port <= 65535
                and 1 <= args.control_port <= 65535
                and 1 <= args.discovery_port <= 65535):
            raise ValueError("Transfer, V2 and discovery ports must be between 1 and 65535.")
        if args.port == args.v2_port:
            raise ValueError("V1 and V2 TCP ports must be different.")
        if args.control_port in {args.port, args.v2_port}:
            raise ValueError("MPC2 control port must be distinct from both data ports.")

        from ultra_share_v2 import receive_batch_v2, serve_control_once

        def control_approval_loop() -> None:
            while True:
                try:
                    def approve(peer_name: str, peer_host: str) -> bool:
                        if getattr(args, "auto_approve", False):
                            print(f"\nAuto-approved authenticated phone: {peer_name} ({peer_host})")
                            return True
                        try:
                            answer = input(
                                f"\n{peer_name} ({peer_host}) requests Ultra Share access. Accept? [y/N]: "
                            ).strip().lower()
                        except EOFError:
                            return False
                        return answer in {"y", "yes"}
                    serve_control_once(
                        args.control_port, secret, args.name, approve
                    )
                except (ConnectionError, OSError, ValueError, PermissionError) as failure:
                    print(f"Control request rejected or interrupted: {failure}", file=sys.stderr)
                    time.sleep(0.4)

        def v2_receiver_loop() -> None:
            while True:
                try:
                    outcomes = receive_batch_v2(args.v2_port, secret, args.output)
                    completed = sum(item["status"] == 2 for item in outcomes)
                    print(f"\nV2 batch received: {completed}/{len(outcomes)} files verified.")
                except (ConnectionError, OSError, ValueError, PermissionError) as failure:
                    print(f"V2 transfer rejected or interrupted: {failure}", file=sys.stderr)
                    time.sleep(0.4)

        threading.Thread(
            target=v2_receiver_loop, name="ultrashare-v2-receiver", daemon=True
        ).start()
        threading.Thread(
            target=control_approval_loop, name="ultrashare-control-server", daemon=True
        ).start()

        responder = threading.Thread(
            target=discovery_responder,
            args=(args.discovery_port, args.port, args.name, args.v2_port),
            daemon=True,
        )
        responder.start()
        print(f"V1/V2 data active on TCP {args.port}/{args.v2_port}; MPC2 control on TCP {args.control_port}. Press Ctrl+C to stop.")
        while True:
            try:
                receive_one(args.port, secret, args.output)
            except (ConnectionError, OSError, ValueError, PermissionError) as exc:
                print(f"Transfer rejected or interrupted: {exc}", file=sys.stderr)
    except KeyboardInterrupt:
        print("\nStopped.")
        return 0
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
