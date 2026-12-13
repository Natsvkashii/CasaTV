#!/usr/bin/env python3
"""
CasaTV Authenticated USB / HTTP Sync Client for Mac.

Communicates with /api/system/mac-sync/* over ADB USB port forwarding
(or an explicit --base-url for testing). Never exposes credentials or PINs.
"""

from __future__ import annotations

import argparse
import getpass
import hashlib
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Dict, Optional, Tuple


class AdbForwardSession:
    def __init__(self, adb_bin: Optional[str] = None, explicit_url: Optional[str] = None) -> None:
        self.explicit_url = explicit_url.rstrip("/") if explicit_url else None
        self.adb_bin = adb_bin or self._find_adb()
        self.forwarded_port: Optional[int] = None

    @staticmethod
    def _find_adb() -> str:
        candidates = [
            Path(__file__).resolve().parents[2] / ".toolchain" / "platform-tools" / "adb",
            Path.home() / "Library" / "Android" / "sdk" / "platform-tools" / "adb",
        ]
        for c in candidates:
            if c.exists():
                return str(c)
        return "adb"

    def __enter__(self) -> str:
        if self.explicit_url:
            return self.explicit_url
        res = subprocess.run(
            [self.adb_bin, "-d", "forward", "--no-rebind", "tcp:0", "tcp:8787"],
            capture_output=True,
            text=True,
            check=True,
        )
        port_str = res.stdout.strip().splitlines()[-1].strip()
        self.forwarded_port = int(port_str)
        return f"http://127.0.0.1:{self.forwarded_port}"

    def __exit__(self, exc_type, exc, tb) -> None:
        if self.forwarded_port is not None:
            subprocess.run(
                [self.adb_bin, "-d", "forward", "--remove", f"tcp:{self.forwarded_port}"],
                capture_output=True,
                text=True,
            )


class MacSyncClient:
    def __init__(self, base_url: str, admin_pin: str) -> None:
        self.base_url = base_url.rstrip("/")
        self.admin_pin = admin_pin

    def _request(
        self,
        method: str,
        path: str,
        body: Optional[bytes] = None,
        headers: Optional[Dict[str, str]] = None,
        timeout: int = 120,
    ) -> Tuple[int, Dict[str, str], bytes]:
        hdrs = {"X-Admin-Pin": self.admin_pin}
        if headers:
            hdrs.update(headers)
        req = urllib.request.Request(f"{self.base_url}{path}", data=body, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                resp_headers = {k.lower(): v for k, v in resp.headers.items()}
                return resp.status, resp_headers, resp.read()
        except urllib.error.HTTPError as e:
            err_body = e.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {e.code} on {path}: {err_body}") from e

    def _json(self, method: str, path: str, payload: Optional[dict] = None, timeout: int = 60) -> dict:
        data = json.dumps(payload).encode("utf-8") if payload is not None else (b"" if method == "POST" else None)
        hdrs = {"Content-Type": "application/json"} if payload is not None else None
        _, _, raw = self._request(method, path, body=data, headers=hdrs, timeout=timeout)
        return json.loads(raw.decode("utf-8"))

    def status(self) -> dict:
        return self._json("GET", "/api/system/mac-sync/status")

    def freeze(self, enabled: bool) -> dict:
        return self._json("POST", "/api/system/mac-sync/freeze", {"enabled": enabled})

    def snapshot_begin(self) -> dict:
        return self._json("POST", "/api/system/mac-sync/snapshot/begin", timeout=120)

    def snapshot_end(self, snapshot_id: Optional[str] = None) -> dict:
        payload = {"snapshotId": snapshot_id} if snapshot_id else {}
        return self._json("POST", "/api/system/mac-sync/snapshot/end", payload)

    def user_state(self) -> dict:
        return self._json("GET", "/api/system/mac-sync/user-state", timeout=120)

    def verify_staged(self) -> dict:
        return self._json("POST", "/api/system/mac-sync/restore/verify", timeout=180)

    def arm_swap(self, expected_bytes: int = 0) -> dict:
        payload = {"expectedBytes": expected_bytes} if expected_bytes > 0 else {}
        return self._json("POST", "/api/system/mac-sync/restore/arm-swap", payload, timeout=60)

    def cleanup_backup(self) -> dict:
        return self._json("POST", "/api/system/mac-sync/restore/cleanup-backup", timeout=120)

    def pull_snapshot(
        self,
        out_path: Path,
        chunk_bytes: int = 4 * 1024 * 1024,
        resume: bool = True,
        close_snapshot: bool = True,
    ) -> dict:
        out_path = out_path.resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        part_path = out_path.with_name(out_path.name + ".part")
        meta_path = out_path.with_name(out_path.name + ".meta.json")

        snap_id: Optional[str] = None
        total_bytes: int = 0
        offset: int = 0

        if resume and part_path.exists() and meta_path.exists():
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            st = self.status()
            if st.get("activeSnapshotId") == meta.get("snapshotId") and part_path.stat().st_size >= int(meta.get("bytesDone", 0)):
                snap_id = meta["snapshotId"]
                total_bytes = int(meta["dbBytes"])
                offset = int(meta["bytesDone"])

        if snap_id is None:
            manifest = self.snapshot_begin()
            snap_id = manifest["snapshotId"]
            total_bytes = int(manifest["dbBytes"])
            offset = 0
            if part_path.exists():
                part_path.unlink()
            meta_path.write_text(
                json.dumps({"snapshotId": snap_id, "dbBytes": total_bytes, "bytesDone": 0}),
                encoding="utf-8",
            )

        t0 = time.time()
        started_offset = offset
        mode = "r+b" if part_path.exists() and offset > 0 else "wb"
        try:
            with part_path.open(mode) as fh:
                fh.seek(offset)
                while offset < total_bytes:
                    req_len = min(chunk_bytes, total_bytes - offset)
                    q = urllib.parse.urlencode({"id": snap_id, "offset": offset, "length": req_len})
                    _, hdrs, chunk = self._request("GET", f"/api/system/mac-sync/snapshot/chunk?{q}", timeout=120)
                    if not chunk:
                        raise RuntimeError(f"Empty chunk returned at offset {offset}/{total_bytes}")
                    expected_sha = hdrs.get("x-chunk-sha256", "").strip().lower()
                    actual_sha = hashlib.sha256(chunk).hexdigest().lower()
                    if expected_sha and actual_sha != expected_sha:
                        raise RuntimeError(f"SHA-256 mismatch at offset {offset}: {actual_sha} != {expected_sha}")
                    fh.write(chunk)
                    fh.flush()
                    offset += len(chunk)
                    meta_path.write_text(
                        json.dumps({"snapshotId": snap_id, "dbBytes": total_bytes, "bytesDone": offset}),
                        encoding="utf-8",
                    )
            part_path.replace(out_path)
            try:
                os.chmod(out_path, 0o600)
            except OSError:
                pass
            if meta_path.exists():
                meta_path.unlink()
        finally:
            if close_snapshot and offset >= total_bytes:
                self.snapshot_end(snap_id)

        elapsed = max(0.001, time.time() - t0)
        transferred = offset - started_offset
        return {
            "snapshotId": snap_id,
            "bytes": offset,
            "elapsedSec": round(elapsed, 3),
            "mibPerSec": round((transferred / (1024 * 1024)) / elapsed, 2),
        }

    def push_staged(
        self,
        file_path: Path,
        stage_id: Optional[str] = None,
        chunk_bytes: int = 4 * 1024 * 1024,
        verify: bool = True,
    ) -> dict:
        file_path = file_path.resolve()
        total_bytes = file_path.stat().st_size
        sid = stage_id or f"stage_{int(time.time())}"
        t0 = time.time()
        offset = 0
        next_log_bytes = 1024 * 1024 * 1024
        with file_path.open("rb") as fh:
            while offset < total_bytes:
                chunk = fh.read(chunk_bytes)
                if not chunk:
                    break
                sha = hashlib.sha256(chunk).hexdigest().lower()
                q = urllib.parse.urlencode({"id": sid, "offset": offset, "sha256": sha})
                self._request(
                    "POST",
                    f"/api/system/mac-sync/restore/chunk?{q}",
                    body=chunk,
                    headers={"Content-Type": "application/octet-stream"},
                    timeout=120,
                )
                offset += len(chunk)
                if offset >= next_log_bytes or offset >= total_bytes:
                    elapsed_now = max(0.001, time.time() - t0)
                    pct = (offset * 100.0 / total_bytes) if total_bytes else 100.0
                    mib_s = (offset / (1024 * 1024)) / elapsed_now
                    print(
                        f"[push-staged] {offset / (1024**3):.2f}/{total_bytes / (1024**3):.2f} GiB ({pct:.1f}%) @ {mib_s:.2f} MiB/s",
                        file=sys.stderr,
                        flush=True,
                    )
                    next_log_bytes += 1024 * 1024 * 1024
        elapsed = max(0.001, time.time() - t0)
        res = {
            "stageId": sid,
            "bytes": offset,
            "elapsedSec": round(elapsed, 3),
            "mibPerSec": round((offset / (1024 * 1024)) / elapsed, 2),
        }
        if verify:
            res["verify"] = self.verify_staged()
        return res


def _resolve_pin(pin_arg: Optional[str]) -> str:
    if pin_arg:
        return pin_arg
    env_pin = os.environ.get("CASATV_ADMIN_PIN", "").strip()
    if env_pin:
        return env_pin
    return getpass.getpass("CasaTV Admin PIN: ").strip()


def main() -> int:
    parser = argparse.ArgumentParser(description="CasaTV Mac USB Sync Client")
    parser.add_argument("--base-url", default=None, help="Explicit HTTP URL (skips ADB forward)")
    parser.add_argument("--pin", default=None, help="Admin PIN (or set CASATV_ADMIN_PIN)")
    parser.add_argument("--chunk-mb", type=int, default=4, help="Chunk size in MiB (default: 4)")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status")
    sub.add_parser("freeze")
    sub.add_parser("unfreeze")

    p_pull = sub.add_parser("pull-snapshot")
    p_pull.add_argument("--out", required=True, type=Path)
    p_pull.add_argument("--no-resume", action="store_true")

    p_user = sub.add_parser("pull-user-state")
    p_user.add_argument("--out", required=True, type=Path)

    p_push = sub.add_parser("push-staged")
    p_push.add_argument("--file", required=True, type=Path)
    p_push.add_argument("--no-verify", action="store_true")

    sub.add_parser("verify-staged")

    p_arm = sub.add_parser("arm-swap")
    p_arm.add_argument("--expected-bytes", type=int, default=0)

    sub.add_parser("cleanup-backup")

    args = parser.parse_args()
    pin = _resolve_pin(args.pin)
    chunk_bytes = max(1, min(16, args.chunk_mb)) * 1024 * 1024

    with AdbForwardSession(explicit_url=args.base_url) as url:
        client = MacSyncClient(url, pin)
        if args.cmd == "status":
            print(json.dumps(client.status(), indent=2))
        elif args.cmd == "freeze":
            print(json.dumps(client.freeze(True), indent=2))
        elif args.cmd == "unfreeze":
            print(json.dumps(client.freeze(False), indent=2))
        elif args.cmd == "pull-snapshot":
            print(json.dumps(client.pull_snapshot(args.out, chunk_bytes=chunk_bytes, resume=not args.no_resume), indent=2))
        elif args.cmd == "pull-user-state":
            state = client.user_state()
            args.out.parent.mkdir(parents=True, exist_ok=True)
            args.out.write_text(json.dumps(state, indent=2), encoding="utf-8")
            print(json.dumps({"ok": True, "out": str(args.out), "profiles": len(state.get("profiles", [])), "library": len(state.get("profile_library", []))}))
        elif args.cmd == "push-staged":
            print(json.dumps(client.push_staged(args.file, chunk_bytes=chunk_bytes, verify=not args.no_verify), indent=2))
        elif args.cmd == "verify-staged":
            print(json.dumps(client.verify_staged(), indent=2))
        elif args.cmd == "arm-swap":
            print(json.dumps(client.arm_swap(expected_bytes=args.expected_bytes), indent=2))
        elif args.cmd == "cleanup-backup":
            print(json.dumps(client.cleanup_backup(), indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
