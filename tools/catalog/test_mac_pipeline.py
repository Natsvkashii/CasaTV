#!/usr/bin/env python3
"""
End-to-end synthetic test suite for CasaTV's Mac snapshot, optimization,
delta user-state preservation, format/token safety, and staged restore verification.
"""

from __future__ import annotations

import hashlib
import json
import sqlite3
import tempfile
import threading
import time
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import mac_optimizer
import mac_sync


def create_synthetic_casatv_db(db_path: Path) -> None:
    conn = sqlite3.connect(str(db_path))
    conn.executescript(
        """
        PRAGMA journal_mode=WAL;
        CREATE TABLE profiles (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            avatar TEXT NOT NULL,
            language TEXT NOT NULL,
            country TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            pin_hash TEXT NOT NULL DEFAULT '',
            pin_prompt_dismissed INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE playlists (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            url TEXT NOT NULL DEFAULT '',
            enabled INTEGER NOT NULL DEFAULT 1,
            channel_count INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL DEFAULT 'ok',
            last_error TEXT NOT NULL DEFAULT '',
            added_at INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL DEFAULT 0,
            content_hash TEXT NOT NULL DEFAULT ''
        );
        CREATE TABLE channels (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            url TEXT NOT NULL,
            logo TEXT,
            category TEXT NOT NULL DEFAULT '',
            language TEXT NOT NULL DEFAULT '',
            country TEXT NOT NULL DEFAULT '',
            tvg_id TEXT NOT NULL DEFAULT '',
            quality TEXT NOT NULL DEFAULT '',
            number INTEGER NOT NULL DEFAULT 0,
            added_at INTEGER NOT NULL DEFAULT 0,
            playlist_id TEXT NOT NULL DEFAULT 'default',
            content_type TEXT NOT NULL DEFAULT 'live'
        );
        CREATE TABLE playlist_channels (
            playlist_id TEXT NOT NULL,
            channel_id TEXT NOT NULL,
            position INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (playlist_id, channel_id)
        );
        CREATE TABLE profile_library (
            profile_id TEXT NOT NULL,
            item_id TEXT NOT NULL,
            favorite INTEGER NOT NULL DEFAULT 0,
            last_played_at INTEGER NOT NULL DEFAULT 0,
            watch_count INTEGER NOT NULL DEFAULT 0,
            position_ms INTEGER NOT NULL DEFAULT 0,
            duration_ms INTEGER NOT NULL DEFAULT 0,
            watched INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (profile_id, item_id)
        );
        CREATE TABLE watch_history (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            profile_id TEXT NOT NULL,
            item_id TEXT NOT NULL,
            channel_name TEXT NOT NULL,
            content_type TEXT NOT NULL DEFAULT 'live',
            country TEXT NOT NULL DEFAULT '',
            logo TEXT NOT NULL DEFAULT '',
            started_at INTEGER NOT NULL,
            ended_at INTEGER NOT NULL,
            duration_sec INTEGER NOT NULL DEFAULT 0,
            device_name TEXT NOT NULL DEFAULT ''
        );
        CREATE TABLE channel_source_prefs (
            group_key TEXT PRIMARY KEY,
            preferred_url TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE live_canonical_map (
            channel_id TEXT PRIMARY KEY,
            group_key TEXT NOT NULL,
            is_primary INTEGER NOT NULL DEFAULT 0,
            source_count INTEGER NOT NULL DEFAULT 1
        );
        CREATE TABLE xtream_accounts (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            host TEXT NOT NULL,
            scheme TEXT NOT NULL DEFAULT 'http',
            username TEXT NOT NULL,
            password TEXT NOT NULL,
            playlist_id TEXT NOT NULL DEFAULT '',
            xtream_status TEXT NOT NULL DEFAULT '',
            exp_date INTEGER NOT NULL DEFAULT 0,
            max_connections INTEGER NOT NULL DEFAULT 0,
            fail_count INTEGER NOT NULL DEFAULT 0,
            cooldown_until INTEGER NOT NULL DEFAULT 0,
            last_fail_at INTEGER NOT NULL DEFAULT 0,
            last_ok_at INTEGER NOT NULL DEFAULT 0,
            last_checked_at INTEGER NOT NULL DEFAULT 0,
            added_at INTEGER NOT NULL DEFAULT 0,
            UNIQUE(host, username, password)
        );
        """
    )
    now = 1796000000
    conn.execute(
        "INSERT INTO profiles VALUES ('p1', 'Marco', 'avatar1', 'it', 'IT', ?, ?, '', 0)",
        (now, now),
    )
    pls = [
        ("pl1", "Host1 UserA", 1, now),
        ("pl2", "Host1 UserB", 1, now),
        ("pl3", "Host1 UserC", 1, now),
    ]
    for pid, name, en, ts in pls:
        conn.execute(
            "INSERT INTO playlists(id, name, enabled, added_at, updated_at) VALUES (?, ?, ?, ?, ?)",
            (pid, name, en, ts, ts),
        )

    users = [("pl1", "userA", "passA"), ("pl2", "userB", "passB"), ("pl3", "userC", "passC")]
    num = 1
    for stream_id in range(1001, 1201):
        for pid, u, p in users:
            # Padding in name/logo makes file size reduction clear after VACUUM
            pad = " " + ("x" * 200)
            cid = f"ch_{pid}_{stream_id}"
            url = f"http://stream.example.com:80/live/{u}/{p}/{stream_id}.ts"
            conn.execute(
                "INSERT INTO channels VALUES (?, ?, ?, '', 'IT', 'it', 'IT', '', 'HD', ?, ?, ?, 'live')",
                (cid, f"Canale {stream_id}{pad}", url, num, now, pid),
            )
            conn.execute(
                "INSERT INTO playlist_channels VALUES (?, ?, ?)",
                (pid, cid, num),
            )
            num += 1

    # Format & query-token variants of stream 5000 must NEVER be merged together
    variants = [
        ("var_ts", "http://stream.example.com/live/userA/passA/5000.ts"),
        ("var_m3u8", "http://stream.example.com/live/userA/passA/5000.m3u8"),
        ("var_tok", "http://stream.example.com/live/userA/passA/5000.ts?token=xyz"),
    ]
    for cid, url in variants:
        conn.execute(
            "INSERT INTO channels VALUES (?, ?, ?, '', 'IT', 'it', 'IT', '', 'FHD', ?, ?, 'pl1', 'live')",
            (cid, f"Special {cid}", url, num, now),
        )
        conn.execute("INSERT INTO playlist_channels VALUES ('pl1', ?, ?)", (cid, num))
        num += 1

    # Initial favorite pointing to a non-lowest copy so we verify winner/fav preservation
    conn.execute(
        "INSERT INTO profile_library VALUES ('p1', 'ch_pl2_1005', 1, ?, 3, 120000, 3600000, 0)",
        (now,),
    )
    conn.execute(
        "INSERT INTO watch_history(profile_id, item_id, channel_name, content_type, country, logo, started_at, ended_at, duration_sec, device_name) VALUES ('p1', 'ch_pl2_1005', 'Canale 1005', 'live', 'IT', '', ?, ?, 60, 'TV')",
        (now, now + 60),
    )
    conn.execute(
        "INSERT INTO channel_source_prefs VALUES ('it|canale1005', 'http://stream.example.com/live/userB/passB/1005.ts', ?)",
        (now,),
    )
    conn.commit()
    conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    conn.close()


class MacPipelineEndToEndTest(unittest.TestCase):
    def test_snapshot_resume_optimize_merge_and_verify(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tdir = Path(tmp)
            src_db = tdir / "casatv-server.db"
            staged_db = tdir / "casatv-server.db.staged"
            create_synthetic_casatv_db(src_db)
            src_bytes = src_db.read_bytes()
            src_sha = hashlib.sha256(src_bytes).hexdigest()

            state = {
                "frozen": False,
                "snap_id": None,
                "fail_chunk_once": True,
                "user_state": {
                    "profiles": [
                        {
                            "id": "p1",
                            "name": "Marco",
                            "avatar": "avatar1",
                            "language": "it",
                            "country": "IT",
                            "created_at": 1796000000,
                            "updated_at": 1796000000,
                            "pin_hash": "",
                            "pin_prompt_dismissed": 0,
                        },
                        {
                            "id": "p2",
                            "name": "Elena",
                            "avatar": "avatar2",
                            "language": "it",
                            "country": "IT",
                            "created_at": 1796005000,
                            "updated_at": 1796005000,
                            "pin_hash": "",
                            "pin_prompt_dismissed": 0,
                        },
                    ],
                    "profile_library": [
                        {
                            "profile_id": "p2",
                            # User favorited the pl3 copy AFTER snapshot while Mac was working!
                            "item_id": "ch_pl3_1010",
                            "favorite": 1,
                            "last_played_at": 1796005100,
                            "watch_count": 1,
                            "position_ms": 45000,
                            "duration_ms": 90000,
                            "watched": 0,
                            "channel_url": "http://stream.example.com:80/live/userC/passC/1010.ts",
                        }
                    ],
                    "watch_history": [
                        {
                            "profile_id": "p2",
                            "item_id": "ch_pl3_1010",
                            "channel_name": "Canale 1010",
                            "content_type": "live",
                            "country": "IT",
                            "logo": "",
                            "started_at": 1796005100,
                            "ended_at": 1796005300,
                            "duration_sec": 200,
                            "device_name": "Xiaomi TV",
                            "channel_url": "http://stream.example.com:80/live/userC/passC/1010.ts",
                        }
                    ],
                    "channel_source_prefs": [],
                    "xtream_accounts": [],
                    "playlists": [{"id": "pl1", "name": "Host1 UserA", "enabled": 1}],
                },
            }

            class Handler(BaseHTTPRequestHandler):
                def log_message(self, format, *args):
                    pass

                def do_GET(self):
                    if self.headers.get("X-Admin-Pin") != "4514":
                        self.send_response(401)
                        self.end_headers()
                        return
                    parsed = urllib.parse.urlparse(self.path)
                    if parsed.path == "/api/system/mac-sync/status":
                        body = json.dumps(
                            {
                                "ok": True,
                                "catalogFrozen": state["frozen"],
                                "activeSnapshotId": state["snap_id"],
                                "dbBytes": len(src_bytes),
                            }
                        ).encode()
                        self.send_response(200)
                        self.send_header("Content-Type", "application/json")
                        self.end_headers()
                        self.wfile.write(body)
                        return
                    if parsed.path == "/api/system/mac-sync/snapshot/chunk":
                        qs = urllib.parse.parse_qs(parsed.query)
                        sid = qs["id"][0]
                        off = int(qs["offset"][0])
                        length = int(qs["length"][0])
                        if sid != state["snap_id"]:
                            self.send_response(404)
                            self.end_headers()
                            return
                        if state["fail_chunk_once"] and off > 0:
                            state["fail_chunk_once"] = False
                            self.send_response(500)
                            self.end_headers()
                            return
                        chunk = src_bytes[off : off + length]
                        sha = hashlib.sha256(chunk).hexdigest()
                        self.send_response(200)
                        self.send_header("Content-Type", "application/octet-stream")
                        self.send_header("X-Chunk-Sha256", sha)
                        self.send_header("Content-Length", str(len(chunk)))
                        self.end_headers()
                        self.wfile.write(chunk)
                        return
                    if parsed.path == "/api/system/mac-sync/user-state":
                        body = json.dumps(state["user_state"]).encode()
                        self.send_response(200)
                        self.send_header("Content-Type", "application/json")
                        self.end_headers()
                        self.wfile.write(body)
                        return
                    self.send_response(404)
                    self.end_headers()

                def do_POST(self):
                    if self.headers.get("X-Admin-Pin") != "4514":
                        self.send_response(401)
                        self.end_headers()
                        return
                    parsed = urllib.parse.urlparse(self.path)
                    clen = int(self.headers.get("Content-Length", "0"))
                    raw = self.rfile.read(clen) if clen > 0 else b""
                    if parsed.path == "/api/system/mac-sync/freeze":
                        req = json.loads(raw.decode() or "{}")
                        state["frozen"] = bool(req.get("enabled", True))
                        self.send_response(200)
                        self.end_headers()
                        self.wfile.write(json.dumps({"ok": True, "catalogFrozen": state["frozen"]}).encode())
                        return
                    if parsed.path == "/api/system/mac-sync/snapshot/begin":
                        state["snap_id"] = "snap_test_001"
                        self.send_response(200)
                        self.end_headers()
                        self.wfile.write(
                            json.dumps(
                                {
                                    "ok": True,
                                    "snapshotId": state["snap_id"],
                                    "dbBytes": len(src_bytes),
                                    "pageSize": 4096,
                                    "pageCount": len(src_bytes) // 4096,
                                    "startedAtMs": int(time.time() * 1000),
                                }
                            ).encode()
                        )
                        return
                    if parsed.path == "/api/system/mac-sync/snapshot/end":
                        state["snap_id"] = None
                        self.send_response(200)
                        self.end_headers()
                        self.wfile.write(json.dumps({"ok": True, "closed": True}).encode())
                        return
                    if parsed.path == "/api/system/mac-sync/restore/chunk":
                        qs = urllib.parse.parse_qs(parsed.query)
                        off = int(qs["offset"][0])
                        exp_sha = qs["sha256"][0]
                        if hashlib.sha256(raw).hexdigest().lower() != exp_sha.lower():
                            self.send_response(400)
                            self.end_headers()
                            return
                        mode = "r+b" if staged_db.exists() and off > 0 else "wb"
                        with staged_db.open(mode) as fh:
                            fh.seek(off)
                            fh.write(raw)
                        self.send_response(200)
                        self.end_headers()
                        self.wfile.write(json.dumps({"ok": True, "bytes": len(raw)}).encode())
                        return
                    if parsed.path == "/api/system/mac-sync/restore/verify":
                        c = sqlite3.connect(str(staged_db))
                        qc = c.execute("PRAGMA quick_check").fetchone()[0]
                        ch_cnt = c.execute("SELECT COUNT(*) FROM channels").fetchone()[0]
                        fav_cnt = c.execute("SELECT COUNT(*) FROM profile_library WHERE favorite = 1").fetchone()[0]
                        prof_cnt = c.execute("SELECT COUNT(*) FROM profiles").fetchone()[0]
                        c.close()
                        self.send_response(200)
                        self.end_headers()
                        self.wfile.write(
                            json.dumps(
                                {
                                    "ok": qc == "ok",
                                    "quickCheckOk": qc == "ok",
                                    "channelsCount": ch_cnt,
                                    "favoritesCount": fav_cnt,
                                    "profilesCount": prof_cnt,
                                }
                            ).encode()
                        )
                        return

            srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
            port = srv.server_address[1]
            th = threading.Thread(target=srv.serve_forever, daemon=True)
            th.start()
            try:
                client = mac_sync.MacSyncClient(f"http://127.0.0.1:{port}", "4514")
                self.assertTrue(client.freeze(True)["catalogFrozen"])

                snap_copy = tdir / "mac_snapshot.db"
                # 1st attempt intentionally fails at chunk 2 -> simulates USB disconnect
                with self.assertRaises(RuntimeError):
                    client.pull_snapshot(snap_copy, chunk_bytes=64 * 1024, resume=True)

                # Resume succeeds cleanly without losing chunk 1 or restarting from 0
                pull_res = client.pull_snapshot(snap_copy, chunk_bytes=64 * 1024, resume=True)
                self.assertEqual(pull_res["bytes"], len(src_bytes))
                self.assertEqual(hashlib.sha256(snap_copy.read_bytes()).hexdigest(), src_sha)

                user_state_file = tdir / "user-state.json"
                user_state_file.write_text(json.dumps(client.user_state()), encoding="utf-8")

                opt_copy = tdir / "mac_optimized.db"
                report = mac_optimizer.optimize_database(
                    input_path=snap_copy,
                    output_path=opt_copy,
                    user_state_path=user_state_file,
                    allow_tight_space=True,
                )

                # Verify original snapshot untouched
                self.assertEqual(hashlib.sha256(snap_copy.read_bytes()).hexdigest(), src_sha)
                self.assertEqual(report.integrity_check, "ok")
                self.assertEqual(report.foreign_key_issues, 0)
                self.assertGreater(report.saved_bytes, 0)
                self.assertEqual(report.xtream_accounts_harvested, 3)
                # 200 duplicate groups * 2 extra copies merged = 400 merged; 200 canonical + 3 format/token variants = 203 channels
                self.assertEqual(report.duplicates_merged, 400)
                self.assertEqual(report.after_counts["channels"], 203)
                self.assertEqual(report.after_counts["playlists"], 3)
                # Each canonical channel keeps playlist_channels links for all 3 playlists (200*3 + 3 = 603)
                self.assertEqual(report.after_counts["playlist_channels"], 603)
                self.assertEqual(report.profiles_after, 2)
                self.assertEqual(report.favorites_after, 2)

                # Verify push_staged + remote verify
                push_res = client.push_staged(opt_copy, chunk_bytes=64 * 1024, verify=True)
                self.assertTrue(push_res["verify"]["ok"])
                self.assertEqual(push_res["verify"]["channelsCount"], 203)
                self.assertEqual(push_res["verify"]["favoritesCount"], 2)
                self.assertEqual(push_res["verify"]["profilesCount"], 2)
            finally:
                srv.shutdown()
                srv.server_close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
