#!/usr/bin/env python3
"""
CasaTV Mac Offline Database Optimizer.

Operates strictly on a working copy of a verified CasaTV SQLite snapshot,
never modifying the original snapshot file. Preserves:
- All playlists & playlist_channels associations
- Distinct Xtream credentials (harvested into xtream_accounts)
- Format (.ts/.m3u8/.mp4) and query-token variants (never merged across formats/tokens)
- Profiles, favorites, VOD progress, watch history, and post-snapshot user writes
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import sqlite3
import sys
import time
import zlib
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

NUM_SHARDS = 64
FTS_SHADOW_SUFFIXES = ("_content", "_segments", "_segdir", "_docsize", "_stat", "_data", "_idx", "_config")

XTREAM_PATH_TYPED_RE = re.compile(
    r"^(https?)://([^/]+)/(live|movie|series)/([^/?#]+)/([^/?#]+)/([^#]+)$",
    re.IGNORECASE,
)
XTREAM_PATH_BARE_RE = re.compile(
    r"^(https?)://([^/]+)/([^/?#]+)/([^/?#]+)/(\d+(?:\.[a-z0-9]+)?(?:\?[^#]*)?)$",
    re.IGNORECASE,
)
STREAM_TAIL_ID_RE = re.compile(r"^(\d+)(\.[a-z0-9]+)?(?:\?(.*))?$", re.IGNORECASE)


def normalize_xtream_host_port(scheme: str, authority: str) -> str:
    raw = authority.strip().lower()
    s = scheme.strip().lower()
    if s == "http" and raw.endswith(":80"):
        return raw[:-3]
    if s == "https" and raw.endswith(":443"):
        return raw[:-4]
    return raw


def parse_xtream_url(url: str, content_type: str = "live") -> Optional[Tuple[str, str, str, str, str, str]]:
    """
    Returns (scheme, host_port, type_seg, username, password, mirror_key) or None.
    mirror_key includes host, type, stream_id, extension, and query token so
    different formats (.ts vs .m3u8) or query tokens are NEVER merged together.
    """
    trimmed = (url or "").strip()
    m = XTREAM_PATH_TYPED_RE.match(trimmed)
    if m:
        scheme = m.group(1).lower()
        host = normalize_xtream_host_port(scheme, m.group(2))
        type_seg = m.group(3).lower()
        user, pwd, tail = m.group(4), m.group(5), m.group(6)
    else:
        mb = XTREAM_PATH_BARE_RE.match(trimmed)
        if not mb:
            return None
        scheme = mb.group(1).lower()
        host = normalize_xtream_host_port(scheme, mb.group(2))
        type_seg = (content_type or "live").strip().lower() or "live"
        user, pwd, tail = mb.group(3), mb.group(4), mb.group(5)

    tm = STREAM_TAIL_ID_RE.match(tail)
    if not tm:
        return None
    stream_id = tm.group(1)
    ext = (tm.group(2) or "").lower()
    query = tm.group(3) or ""
    mirror_key = f"{host}|{type_seg}|{stream_id}|{ext}|{query}"
    return scheme, host, type_seg, user, pwd, mirror_key


@dataclass
class OptimizationReport:
    input_bytes: int
    output_bytes: int
    saved_bytes: int
    elapsed_sec: float
    integrity_check: str
    foreign_key_issues: int
    before_counts: Dict[str, int]
    after_counts: Dict[str, int]
    xtream_accounts_harvested: int
    duplicates_merged: int
    post_snapshot_updates_applied: int
    favorites_before: int
    favorites_after: int
    profiles_before: int
    profiles_after: int


def _table_exists(conn: sqlite3.Connection, table: str) -> bool:
    cur = conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (table,))
    return cur.fetchone() is not None


def _count_rows(conn: sqlite3.Connection, skip_large: bool = False) -> Dict[str, int]:
    tables = [
        "channels",
        "playlists",
        "playlist_channels",
        "profiles",
        "profile_library",
        "watch_history",
        "xtream_accounts",
        "channel_source_prefs",
    ]
    counts: Dict[str, int] = {}
    for t in tables:
        if skip_large and t in ("channels", "playlist_channels"):
            counts[t] = 0
        elif _table_exists(conn, t):
            counts[t] = conn.execute(f"SELECT COUNT(*) FROM \"{t}\"").fetchone()[0]
        else:
            counts[t] = 0
    return counts


def _log_progress(msg: str) -> None:
    print(f"[mac_optimizer] {msg}", file=sys.stderr, flush=True)


def _tsv_esc(value: Optional[str]) -> str:
    if not value:
        return ""
    if "\\" not in value and "\t" not in value and "\n" not in value and "\r" not in value:
        return value
    return (
        value.replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
    )


def _tsv_unesc(value: str) -> str:
    if "\\" not in value:
        return value
    out: List[str] = []
    i = 0
    n = len(value)
    while i < n:
        ch = value[i]
        if ch == "\\" and i + 1 < n:
            nxt = value[i + 1]
            if nxt == "t":
                out.append("\t")
            elif nxt == "n":
                out.append("\n")
            elif nxt == "r":
                out.append("\r")
            elif nxt == "\\":
                out.append("\\")
            else:
                out.append(ch)
                out.append(nxt)
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _shard_for(key: str) -> int:
    return zlib.crc32(key.encode("utf-8", errors="replace")) & (NUM_SHARDS - 1)


def _is_fts_shadow(table_name: str, fts_tables: Set[str]) -> bool:
    return any(table_name == fts + sfx for fts in fts_tables for sfx in FTS_SHADOW_SUFFIXES)


def _ensure_xtream_accounts_table(conn: sqlite3.Connection) -> None:
    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS xtream_accounts (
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
        )
        """
    )
    conn.execute(
        "CREATE INDEX IF NOT EXISTS idx_xtream_accounts_host ON xtream_accounts(host, fail_count, last_ok_at DESC)"
    )


def _merge_post_snapshot_user_state(
    conn: sqlite3.Connection,
    user_state: dict,
    mirror_winner_by_key: Dict[str, str],
) -> int:
    applied = 0
    now_sec = int(time.time())

    # 1. Profiles
    for p in user_state.get("profiles", []):
        conn.execute(
            """
            INSERT INTO profiles(id, name, avatar, language, country, created_at, updated_at, pin_hash, pin_prompt_dismissed)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                name = CASE WHEN excluded.updated_at >= profiles.updated_at THEN excluded.name ELSE profiles.name END,
                avatar = CASE WHEN excluded.updated_at >= profiles.updated_at THEN excluded.avatar ELSE profiles.avatar END,
                language = CASE WHEN excluded.updated_at >= profiles.updated_at THEN excluded.language ELSE profiles.language END,
                country = CASE WHEN excluded.updated_at >= profiles.updated_at THEN excluded.country ELSE profiles.country END,
                updated_at = MAX(profiles.updated_at, excluded.updated_at),
                pin_hash = CASE WHEN excluded.updated_at >= profiles.updated_at THEN excluded.pin_hash ELSE profiles.pin_hash END,
                pin_prompt_dismissed = MAX(profiles.pin_prompt_dismissed, excluded.pin_prompt_dismissed)
            """,
            (
                p["id"],
                p["name"],
                p["avatar"],
                p["language"],
                p["country"],
                int(p.get("created_at", now_sec)),
                int(p.get("updated_at", now_sec)),
                p.get("pin_hash", ""),
                int(p.get("pin_prompt_dismissed", 0)),
            ),
        )
        applied += 1

    # 2. Playlists enabled flag
    for pl in user_state.get("playlists", []):
        conn.execute(
            "UPDATE playlists SET enabled = ? WHERE id = ?",
            (int(pl.get("enabled", 1)), pl["id"]),
        )

    # 3. Xtream accounts
    for acc in user_state.get("xtream_accounts", []):
        conn.execute(
            """
            INSERT OR IGNORE INTO xtream_accounts
            (host, scheme, username, password, playlist_id, xtream_status, exp_date, max_connections,
             fail_count, cooldown_until, last_fail_at, last_ok_at, last_checked_at, added_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                acc["host"],
                acc.get("scheme", "http"),
                acc["username"],
                acc["password"],
                acc.get("playlist_id", ""),
                acc.get("xtream_status", ""),
                int(acc.get("exp_date", 0)),
                int(acc.get("max_connections", 0)),
                int(acc.get("fail_count", 0)),
                int(acc.get("cooldown_until", 0)),
                int(acc.get("last_fail_at", 0)),
                int(acc.get("last_ok_at", 0)),
                int(acc.get("last_checked_at", 0)),
                int(acc.get("added_at", now_sec)),
            ),
        )

    # 4. channel_source_prefs
    for sp in user_state.get("channel_source_prefs", []):
        conn.execute(
            """
            INSERT INTO channel_source_prefs(group_key, preferred_url, updated_at)
            VALUES (?, ?, ?)
            ON CONFLICT(group_key) DO UPDATE SET
                preferred_url = CASE WHEN excluded.updated_at >= channel_source_prefs.updated_at THEN excluded.preferred_url ELSE channel_source_prefs.preferred_url END,
                updated_at = MAX(channel_source_prefs.updated_at, excluded.updated_at)
            """,
            (sp["group_key"], sp["preferred_url"], int(sp.get("updated_at", now_sec))),
        )
        applied += 1

    def resolve_item_id(raw_id: str, url: str) -> str:
        row = conn.execute("SELECT 1 FROM channels WHERE id = ? LIMIT 1", (raw_id,)).fetchone()
        if row is not None:
            return raw_id
        rem = conn.execute("SELECT new_id FROM _id_remap WHERE old_id = ? LIMIT 1", (raw_id,)).fetchone()
        if rem is not None:
            return rem[0]
        if url:
            parsed = parse_xtream_url(url)
            if parsed and parsed[5] in mirror_winner_by_key:
                return mirror_winner_by_key[parsed[5]]
            by_url = conn.execute("SELECT id FROM channels WHERE url = ? LIMIT 1", (url,)).fetchone()
            if by_url is not None:
                return by_url[0]
        return raw_id

    # 5. profile_library (favorites, VOD progress, watched state)
    for lib in user_state.get("profile_library", []):
        target_id = resolve_item_id(lib["item_id"], lib.get("channel_url", ""))
        conn.execute(
            """
            INSERT INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count, position_ms, duration_ms, watched)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(profile_id, item_id) DO UPDATE SET
                favorite = MAX(profile_library.favorite, excluded.favorite),
                last_played_at = MAX(COALESCE(profile_library.last_played_at, 0), COALESCE(excluded.last_played_at, 0)),
                watch_count = MAX(COALESCE(profile_library.watch_count, 0), COALESCE(excluded.watch_count, 0)),
                position_ms = CASE
                    WHEN COALESCE(excluded.last_played_at, 0) >= COALESCE(profile_library.last_played_at, 0)
                    THEN excluded.position_ms ELSE profile_library.position_ms END,
                duration_ms = CASE
                    WHEN excluded.duration_ms > 0 AND COALESCE(excluded.last_played_at, 0) >= COALESCE(profile_library.last_played_at, 0)
                    THEN excluded.duration_ms ELSE COALESCE(profile_library.duration_ms, 0) END,
                watched = MAX(COALESCE(profile_library.watched, 0), COALESCE(excluded.watched, 0))
            """,
            (
                lib["profile_id"],
                target_id,
                int(lib.get("favorite", 0)),
                int(lib.get("last_played_at", 0)),
                int(lib.get("watch_count", 0)),
                int(lib.get("position_ms", 0)),
                int(lib.get("duration_ms", 0)),
                int(lib.get("watched", 0)),
            ),
        )
        applied += 1

    # 6. watch_history
    for wh in user_state.get("watch_history", []):
        target_id = resolve_item_id(wh["item_id"], wh.get("channel_url", ""))
        existing = conn.execute(
            "SELECT id, ended_at, duration_sec FROM watch_history WHERE profile_id = ? AND item_id = ? AND started_at = ? LIMIT 1",
            (wh["profile_id"], target_id, int(wh["started_at"])),
        ).fetchone()
        if existing is not None:
            conn.execute(
                "UPDATE watch_history SET ended_at = MAX(ended_at, ?), duration_sec = MAX(duration_sec, ?) WHERE id = ?",
                (int(wh["ended_at"]), int(wh["duration_sec"]), existing[0]),
            )
        else:
            conn.execute(
                """
                INSERT INTO watch_history(profile_id, item_id, channel_name, content_type, country, logo, started_at, ended_at, duration_sec, device_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    wh["profile_id"],
                    target_id,
                    wh.get("channel_name", ""),
                    wh.get("content_type", "live"),
                    wh.get("country", ""),
                    wh.get("logo", ""),
                    int(wh["started_at"]),
                    int(wh["ended_at"]),
                    int(wh["duration_sec"]),
                    wh.get("device_name", ""),
                ),
            )
        applied += 1

    return applied


def optimize_database(
    input_path: Path,
    output_path: Path,
    user_state_path: Optional[Path] = None,
    allow_tight_space: bool = False,
) -> OptimizationReport:
    t0 = time.time()
    input_path = input_path.resolve()
    output_path = output_path.resolve()
    if input_path == output_path:
        raise ValueError("input_path and output_path must be different (never modify original snapshot)")
    if not input_path.exists():
        raise FileNotFoundError(f"Snapshot not found: {input_path}")

    input_bytes = input_path.stat().st_size
    output_path.parent.mkdir(parents=True, exist_ok=True)
    disk_free = shutil.disk_usage(output_path.parent).free
    required_bytes = int(input_bytes * 1.1)
    if not allow_tight_space and disk_free < required_bytes:
        raise RuntimeError(
            f"Insufficient free disk space on {output_path.parent}: "
            f"{disk_free / (1024**3):.1f} GiB free < {required_bytes / (1024**3):.1f} GiB recommended "
            "(pass --allow-tight-space to override)"
        )

    work_path = output_path.with_name(output_path.name + ".work")
    scratch_dir = output_path.with_name(output_path.name + ".scratch")
    for stale in (
        work_path,
        work_path.with_name(work_path.name + "-wal"),
        work_path.with_name(work_path.name + "-shm"),
    ):
        if stale.exists():
            stale.unlink()
    if scratch_dir.exists():
        shutil.rmtree(scratch_dir, ignore_errors=True)
    scratch_dir.mkdir(parents=True, exist_ok=True)

    user_state = None
    if user_state_path is not None and user_state_path.exists():
        with user_state_path.open("r", encoding="utf-8") as fh:
            user_state = json.load(fh)

    src_uri = f"file:{input_path.as_posix()}?mode=ro&immutable=1"
    src = sqlite3.connect(src_uri, uri=True)
    dst = sqlite3.connect(str(work_path))
    dst.isolation_level = None

    try:
        user_version = src.execute("PRAGMA user_version").fetchone()[0]
        page_size = src.execute("PRAGMA page_size").fetchone()[0]

        dst.execute(f"PRAGMA page_size = {int(page_size)}")
        dst.execute("PRAGMA auto_vacuum = FULL")
        dst.execute("PRAGMA journal_mode = OFF")
        dst.execute("PRAGMA synchronous = OFF")
        dst.execute("PRAGMA cache_size = -524288")
        dst.execute("PRAGMA temp_store = FILE")
        dst.execute(f"PRAGMA user_version = {int(user_version)}")

        master_rows = src.execute(
            "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE sql IS NOT NULL"
        ).fetchall()

        fts_tables: Set[str] = set()
        fts_ddls: List[Tuple[str, str]] = []
        normal_tables: List[Tuple[str, str]] = []
        index_ddls: List[Tuple[str, str]] = []
        trigger_ddls: List[str] = []

        for obj_type, name, _tbl_name, sql in master_rows:
            upper_sql = sql.lstrip().upper()
            if obj_type == "table" and upper_sql.startswith("CREATE VIRTUAL TABLE"):
                fts_tables.add(name)
                fts_ddls.append((name, sql))

        for obj_type, name, _tbl_name, sql in master_rows:
            upper_sql = sql.lstrip().upper()
            if obj_type == "table":
                if name == "sqlite_sequence" or name in fts_tables or _is_fts_shadow(name, fts_tables):
                    continue
                if upper_sql.startswith("CREATE VIRTUAL TABLE"):
                    continue
                normal_tables.append((name, sql))
            elif obj_type == "index":
                index_ddls.append((name, sql))
            elif obj_type == "trigger":
                trigger_ddls.append(sql)

        for _name, ddl in normal_tables:
            dst.execute(ddl)
        if not _table_exists(dst, "xtream_accounts"):
            _ensure_xtream_accounts_table(dst)

        # Copy all tables except channels & playlist_channels verbatim
        for tname, _ddl in normal_tables:
            if tname in ("channels", "playlist_channels"):
                continue
            cols = [row[1] for row in src.execute(f'PRAGMA table_info("{tname}")').fetchall()]
            if not cols:
                continue
            col_list = ", ".join(f'"{c}"' for c in cols)
            placeholders = ", ".join("?" for _ in cols)
            insert_sql = f'INSERT INTO "{tname}" ({col_list}) VALUES ({placeholders})'
            scur = src.execute(f'SELECT {col_list} FROM "{tname}"')
            dst.execute("BEGIN")
            while True:
                batch = scur.fetchmany(20_000)
                if not batch:
                    break
                dst.executemany(insert_sql, batch)
            dst.execute("COMMIT")

        before_counts = _count_rows(src, skip_large=True)
        favs_before = dst.execute(
            "SELECT COUNT(*) FROM profile_library WHERE favorite = 1"
        ).fetchone()[0] if _table_exists(dst, "profile_library") else 0
        profs_before = before_counts["profiles"]

        protected_fav_ids: Set[str] = set()
        if _table_exists(dst, "profile_library"):
            for (iid,) in dst.execute("SELECT DISTINCT item_id FROM profile_library WHERE favorite = 1"):
                protected_fav_ids.add(iid)

        enabled_playlists: Set[str] = set()
        if _table_exists(dst, "playlists"):
            for (pid,) in dst.execute("SELECT id FROM playlists WHERE enabled = 1"):
                enabled_playlists.add(pid)

        needed_old_ids: Set[str] = set()
        if _table_exists(dst, "profile_library"):
            for (iid,) in dst.execute("SELECT DISTINCT item_id FROM profile_library"):
                needed_old_ids.add(iid)
        if _table_exists(dst, "watch_history"):
            for (iid,) in dst.execute("SELECT DISTINCT item_id FROM watch_history"):
                needed_old_ids.add(iid)

        needed_mkeys: Set[str] = set()
        if user_state is not None:
            for coll_key in ("profile_library", "watch_history"):
                for item in user_state.get(coll_key, []):
                    raw_id = item.get("item_id")
                    if raw_id:
                        needed_old_ids.add(raw_id)
                    raw_url = item.get("channel_url", "")
                    if raw_url:
                        for ct_guess in ("live", item.get("content_type") or "live"):
                            parsed_u = parse_xtream_url(raw_url, ct_guess)
                            if parsed_u:
                                needed_mkeys.add(parsed_u[5])

        # Pass 1: streaming scan of src.channels into 64 hash-sharded TSVs + winner bitmap
        max_rowid = src.execute("SELECT COALESCE(MAX(rowid), 0) FROM channels").fetchone()[0]
        winners_bitmap = bytearray((max_rowid // 8) + 1)

        ch_shard_paths = [scratch_dir / f"ch_shard_{s:02d}.tsv" for s in range(NUM_SHARDS)]
        ch_shard_files = [p.open("w", encoding="utf-8", buffering=1024 * 1024) for p in ch_shard_paths]
        harvested_creds: Dict[Tuple[str, str, str], Tuple[str, str, str, str, str]] = {}
        channels_before = 0

        try:
            cur = src.execute(
                "SELECT rowid, id, url, content_type, playlist_id, COALESCE(tvg_id,''), COALESCE(logo,''), number FROM channels"
            )
            while True:
                batch = cur.fetchmany(50_000)
                if not batch:
                    break
                for rowid, cid, url, ct, pl_id, tvg_id, logo, num in batch:
                    channels_before += 1
                    parsed = parse_xtream_url(url, ct or "live")
                    if not parsed:
                        winners_bitmap[rowid >> 3] |= (1 << (rowid & 7))
                        continue
                    scheme, host, _type_seg, user, pwd, mkey = parsed
                    ckey = (host, user, pwd)
                    if ckey not in harvested_creds:
                        harvested_creds[ckey] = (host, scheme, user, pwd, pl_id or "")
                    rank_bits = (
                        (0 if cid in protected_fav_ids else 4)
                        | (0 if pl_id in enabled_playlists else 2)
                        | (0 if (tvg_id or logo) else 1)
                    )
                    shard_idx = _shard_for(mkey)
                    ch_shard_files[shard_idx].write(
                        f"{_tsv_esc(mkey)}\t{rank_bits}\t{int(num or 0)}\t{_tsv_esc(cid)}\t{rowid}\n"
                    )
                if channels_before % 5_000_000 < len(batch):
                    _log_progress(f"Pass 1 (scan channels): {channels_before:,} rows scanned...")
        finally:
            for fh in ch_shard_files:
                fh.close()

        before_counts["channels"] = channels_before
        _log_progress(
            f"Pass 1 complete: {channels_before:,} channels scanned, {len(harvested_creds):,} unique Xtream accounts"
        )

        now_sec = int(time.time())
        dst.execute("BEGIN")
        dst.executemany(
            """
            INSERT OR IGNORE INTO xtream_accounts(host, scheme, username, password, playlist_id, added_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            [(h, s, u, p, pid, now_sec) for (h, s, u, p, pid) in harvested_creds.values()],
        )
        dst.execute("COMMIT")

        # Pass 2: shard-by-shard deduplication -> set winner bits & emit sharded remap TSVs
        remap_paths = [scratch_dir / f"remap_{s:02d}.tsv" for s in range(NUM_SHARDS)]
        remap_files = [p.open("w", encoding="utf-8", buffering=512 * 1024) for p in remap_paths]
        duplicates_merged = 0
        needed_id_remaps: Dict[str, str] = {}
        needed_mirror_winners: Dict[str, str] = {}

        try:
            for s in range(NUM_SHARDS):
                shard_path = ch_shard_paths[s]
                winners: Dict[str, Tuple[Tuple[int, int, str], str, int]] = {}
                losers: List[Tuple[str, str]] = []
                with shard_path.open("r", encoding="utf-8", buffering=1024 * 1024) as sfh:
                    for line in sfh:
                        parts = line.rstrip("\n").split("\t")
                        mkey = _tsv_unesc(parts[0])
                        rank_bits = int(parts[1])
                        num_i = int(parts[2])
                        cid = _tsv_unesc(parts[3])
                        rowid = int(parts[4])
                        rank = (rank_bits, num_i, cid)
                        prev = winners.get(mkey)
                        if prev is None:
                            winners[mkey] = (rank, cid, rowid)
                        elif rank < prev[0]:
                            losers.append((prev[1], mkey))
                            winners[mkey] = (rank, cid, rowid)
                        else:
                            losers.append((cid, mkey))
                shard_path.unlink(missing_ok=True)

                for mkey, (_rk, w_cid, w_rowid) in winners.items():
                    winners_bitmap[w_rowid >> 3] |= (1 << (w_rowid & 7))
                    if mkey in needed_mkeys:
                        needed_mirror_winners[mkey] = w_cid

                for old_cid, mkey in losers:
                    w_cid = winners[mkey][1]
                    if old_cid != w_cid:
                        duplicates_merged += 1
                        remap_files[_shard_for(old_cid)].write(f"{_tsv_esc(old_cid)}\t{_tsv_esc(w_cid)}\n")
                        if old_cid in needed_old_ids:
                            needed_id_remaps[old_cid] = w_cid

                winners.clear()
                losers.clear()
                if (s + 1) % 8 == 0 or s + 1 == NUM_SHARDS:
                    _log_progress(
                        f"Pass 2 (dedupe shards): {s + 1}/{NUM_SHARDS} shards done, {duplicates_merged:,} duplicates merged"
                    )
        finally:
            for fh in remap_files:
                fh.close()

        # Pass 3: stream winning rows from src.channels -> dst.channels
        ch_cols = [row[1] for row in src.execute('PRAGMA table_info("channels")').fetchall()]
        ch_col_list = ", ".join(f'"{c}"' for c in ch_cols)
        ch_placeholders = ", ".join("?" for _ in ch_cols)
        ch_insert_sql = f"INSERT INTO channels ({ch_col_list}) VALUES ({ch_placeholders})"

        scanned_ch = 0
        written_ch = 0
        pending_ch_rows: List[tuple] = []
        scur_ch = src.execute(f"SELECT rowid, {ch_col_list} FROM channels")
        dst.execute("BEGIN")
        while True:
            batch = scur_ch.fetchmany(50_000)
            if not batch:
                break
            for row in batch:
                scanned_ch += 1
                rowid = row[0]
                if (winners_bitmap[rowid >> 3] >> (rowid & 7)) & 1:
                    pending_ch_rows.append(row[1:])
            if len(pending_ch_rows) >= 100_000:
                dst.executemany(ch_insert_sql, pending_ch_rows)
                dst.execute("COMMIT")
                written_ch += len(pending_ch_rows)
                pending_ch_rows.clear()
                dst.execute("BEGIN")
            if scanned_ch % 5_000_000 < len(batch):
                _log_progress(
                    f"Pass 3 (write winners): {scanned_ch:,}/{channels_before:,} scanned, {written_ch:,} kept"
                )
        if pending_ch_rows:
            dst.executemany(ch_insert_sql, pending_ch_rows)
            written_ch += len(pending_ch_rows)
            pending_ch_rows.clear()
        dst.execute("COMMIT")
        del winners_bitmap
        _log_progress(f"Pass 3 complete: {written_ch:,} channels written (down from {channels_before:,})")

        # Pass 4: stream remap & deduplicate playlist_channels
        has_pc = _table_exists(src, "playlist_channels")
        playlist_channels_before = 0
        pl_counts: Dict[str, int] = {}
        if has_pc:
            pc_in_paths = [scratch_dir / f"pc_in_{s:02d}.tsv" for s in range(NUM_SHARDS)]
            pc_in_files = [p.open("w", encoding="utf-8", buffering=1024 * 1024) for p in pc_in_paths]
            try:
                pc_cur = src.execute("SELECT playlist_id, channel_id, COALESCE(position, 0) FROM playlist_channels")
                while True:
                    batch = pc_cur.fetchmany(50_000)
                    if not batch:
                        break
                    for pl_id, cid, pos in batch:
                        playlist_channels_before += 1
                        pc_in_files[_shard_for(cid)].write(
                            f"{_tsv_esc(pl_id)}\t{_tsv_esc(cid)}\t{int(pos or 0)}\n"
                        )
                    if playlist_channels_before % 10_000_000 < len(batch):
                        _log_progress(f"Pass 4a (partition playlist_channels): {playlist_channels_before:,} rows...")
            finally:
                for fh in pc_in_files:
                    fh.close()

            pl_out_paths = [scratch_dir / f"pl_out_{s:02d}.tsv" for s in range(NUM_SHARDS)]
            pl_out_files = [p.open("w", encoding="utf-8", buffering=1024 * 1024) for p in pl_out_paths]
            try:
                for k in range(NUM_SHARDS):
                    rmap: Dict[str, str] = {}
                    rpath = remap_paths[k]
                    if rpath.exists():
                        with rpath.open("r", encoding="utf-8", buffering=512 * 1024) as rfh:
                            for line in rfh:
                                old_s, new_s = line.rstrip("\n").split("\t")
                                rmap[_tsv_unesc(old_s)] = _tsv_unesc(new_s)
                        rpath.unlink(missing_ok=True)
                    pc_path = pc_in_paths[k]
                    if pc_path.exists():
                        with pc_path.open("r", encoding="utf-8", buffering=1024 * 1024) as pfh:
                            for line in pfh:
                                pl_s, cid_s, pos_s = line.rstrip("\n").split("\t")
                                pl_id = _tsv_unesc(pl_s)
                                cid = _tsv_unesc(cid_s)
                                new_cid = rmap.get(cid, cid)
                                pl_out_files[_shard_for(pl_id)].write(
                                    f"{_tsv_esc(pl_id)}\t{_tsv_esc(new_cid)}\t{pos_s}\n"
                                )
                        pc_path.unlink(missing_ok=True)
                    rmap.clear()
                    if (k + 1) % 16 == 0 or k + 1 == NUM_SHARDS:
                        _log_progress(f"Pass 4b (remap playlist_channels): {k + 1}/{NUM_SHARDS} shards remapped")
            finally:
                for fh in pl_out_files:
                    fh.close()

            written_pc = 0
            for p in range(NUM_SHARDS):
                pl_path = pl_out_paths[p]
                dedup: Dict[Tuple[str, str], int] = {}
                if pl_path.exists():
                    with pl_path.open("r", encoding="utf-8", buffering=1024 * 1024) as lfh:
                        for line in lfh:
                            pl_s, cid_s, pos_s = line.rstrip("\n").split("\t")
                            key = (_tsv_unesc(pl_s), _tsv_unesc(cid_s))
                            pos_i = int(pos_s)
                            prev_pos = dedup.get(key)
                            if prev_pos is None or pos_i < prev_pos:
                                dedup[key] = pos_i
                    pl_path.unlink(missing_ok=True)
                if dedup:
                    rows_out: List[Tuple[str, str, int]] = []
                    for (pl_id, cid), pos_i in sorted(dedup.items()):
                        rows_out.append((pl_id, cid, pos_i))
                        pl_counts[pl_id] = pl_counts.get(pl_id, 0) + 1
                    dedup.clear()
                    dst.execute("BEGIN")
                    for start in range(0, len(rows_out), 100_000):
                        chunk = rows_out[start : start + 100_000]
                        dst.executemany(
                            "INSERT INTO playlist_channels(playlist_id, channel_id, position) VALUES (?, ?, ?)",
                            chunk,
                        )
                        written_pc += len(chunk)
                    dst.execute("COMMIT")
                    rows_out.clear()
                if (p + 1) % 16 == 0 or p + 1 == NUM_SHARDS:
                    _log_progress(f"Pass 4c (write playlist_channels): {p + 1}/{NUM_SHARDS} shards, {written_pc:,} rows")
        else:
            for rpath in remap_paths:
                rpath.unlink(missing_ok=True)
        before_counts["playlist_channels"] = playlist_channels_before

        # Pass 5: remap user-facing tables, apply post-snapshot user-state, update playlist counts
        dst.execute("DROP TABLE IF EXISTS _id_remap")
        dst.execute("CREATE TEMP TABLE _id_remap (old_id TEXT PRIMARY KEY, new_id TEXT NOT NULL)")
        dst.execute("BEGIN")
        if needed_id_remaps:
            dst.executemany(
                "INSERT OR IGNORE INTO _id_remap(old_id, new_id) VALUES (?, ?)",
                list(needed_id_remaps.items()),
            )

            if _table_exists(dst, "profile_library"):
                rows_to_move = dst.execute(
                    """
                    SELECT pl.profile_id, r.new_id, pl.favorite, COALESCE(pl.last_played_at,0),
                           COALESCE(pl.watch_count,0), COALESCE(pl.position_ms,0), COALESCE(pl.duration_ms,0), COALESCE(pl.watched,0)
                    FROM profile_library pl
                    JOIN _id_remap r ON r.old_id = pl.item_id
                    """
                ).fetchall()
                for prof_id, new_id, fav, lpa, wc, pos_ms, dur_ms, watched in rows_to_move:
                    dst.execute(
                        """
                        INSERT INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count, position_ms, duration_ms, watched)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(profile_id, item_id) DO UPDATE SET
                            favorite = MAX(profile_library.favorite, excluded.favorite),
                            last_played_at = MAX(COALESCE(profile_library.last_played_at,0), excluded.last_played_at),
                            watch_count = MAX(COALESCE(profile_library.watch_count,0), excluded.watch_count),
                            position_ms = CASE WHEN excluded.last_played_at >= COALESCE(profile_library.last_played_at,0) THEN excluded.position_ms ELSE profile_library.position_ms END,
                            duration_ms = CASE WHEN excluded.duration_ms > 0 THEN excluded.duration_ms ELSE COALESCE(profile_library.duration_ms,0) END,
                            watched = MAX(COALESCE(profile_library.watched,0), excluded.watched)
                        """,
                        (prof_id, new_id, fav, lpa, wc, pos_ms, dur_ms, watched),
                    )
                dst.execute("DELETE FROM profile_library WHERE item_id IN (SELECT old_id FROM _id_remap)")

            if _table_exists(dst, "watch_history"):
                dst.execute(
                    """
                    UPDATE watch_history
                    SET item_id = COALESCE((SELECT new_id FROM _id_remap WHERE old_id = watch_history.item_id), item_id)
                    WHERE item_id IN (SELECT old_id FROM _id_remap)
                    """
                )

        if _table_exists(dst, "live_canonical_map"):
            dst.execute(
                "DELETE FROM live_canonical_map WHERE NOT EXISTS (SELECT 1 FROM channels c WHERE c.id = live_canonical_map.channel_id)"
            )

        post_applied = 0
        if user_state is not None:
            post_applied = _merge_post_snapshot_user_state(dst, user_state, needed_mirror_winners)

        if _table_exists(dst, "playlists") and has_pc:
            dst.execute("UPDATE playlists SET channel_count = 0")
            dst.executemany(
                "UPDATE playlists SET channel_count = ? WHERE id = ?",
                [(cnt, pid) for pid, cnt in pl_counts.items()],
            )

        dst.execute("COMMIT")
        dst.execute("DROP TABLE IF EXISTS _id_remap")

        # Pass 6: rebuild indexes, virtual FTS tables, triggers, finalize WAL & verify integrity
        _log_progress(f"Pass 6: creating {len(index_ddls)} indexes...")
        for idx_name, idx_ddl in index_ddls:
            t_idx = time.time()
            dst.execute(idx_ddl)
            _log_progress(f"Index {idx_name} created in {time.time() - t_idx:.2f}s")
        dst.execute(
            "CREATE INDEX IF NOT EXISTS idx_xtream_accounts_host ON xtream_accounts(host, fail_count, last_ok_at DESC)"
        )

        for fts_name, fts_ddl in fts_ddls:
            _log_progress(f"Rebuilding FTS virtual table {fts_name}...")
            t_fts = time.time()
            dst.execute(fts_ddl)
            dst.execute(f'INSERT INTO "{fts_name}"("{fts_name}") VALUES(\'rebuild\')')
            _log_progress(f"FTS {fts_name} rebuilt in {time.time() - t_fts:.2f}s")

        for trig_ddl in trigger_ddls:
            dst.execute(trig_ddl)

        dst.execute("PRAGMA journal_mode = WAL").fetchall()
        dst.execute("PRAGMA synchronous = NORMAL").fetchall()
        dst.close()

        dst = sqlite3.connect(str(work_path))
        dst.isolation_level = None
        dst.execute("PRAGMA cache_size = -524288")
        dst.execute("PRAGMA temp_store = FILE")
        dst.execute("PRAGMA synchronous = NORMAL")
        dst.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchall()

        _log_progress("Running PRAGMA integrity_check and foreign_key_check...")
        qc = dst.execute("PRAGMA integrity_check").fetchone()[0]
        fk_issues = len(dst.execute("PRAGMA foreign_key_check").fetchall())
        after_counts = _count_rows(dst)
        favs_after = dst.execute(
            "SELECT COUNT(*) FROM profile_library WHERE favorite = 1"
        ).fetchone()[0] if _table_exists(dst, "profile_library") else 0
        profs_after = after_counts["profiles"]
    finally:
        src.close()
        dst.close()
        if scratch_dir.exists():
            shutil.rmtree(scratch_dir, ignore_errors=True)

    for sidecar in (
        work_path.with_name(work_path.name + "-wal"),
        work_path.with_name(work_path.name + "-shm"),
    ):
        if sidecar.exists() and sidecar.stat().st_size == 0:
            sidecar.unlink()

    if work_path.exists():
        work_path.replace(output_path)
    try:
        os.chmod(output_path, 0o600)
    except OSError:
        pass

    output_bytes = output_path.stat().st_size
    report = OptimizationReport(
        input_bytes=input_bytes,
        output_bytes=output_bytes,
        saved_bytes=max(0, input_bytes - output_bytes),
        elapsed_sec=round(time.time() - t0, 3),
        integrity_check=str(qc),
        foreign_key_issues=fk_issues,
        before_counts=before_counts,
        after_counts=after_counts,
        xtream_accounts_harvested=len(harvested_creds),
        duplicates_merged=duplicates_merged,
        post_snapshot_updates_applied=post_applied,
        favorites_before=favs_before,
        favorites_after=favs_after,
        profiles_before=profs_before,
        profiles_after=profs_after,
    )
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description="Optimize CasaTV SQLite snapshot offline on Mac.")
    parser.add_argument("--input", required=True, type=Path, help="Verified read-only snapshot file")
    parser.add_argument("--output", required=True, type=Path, help="Optimized output SQLite file")
    parser.add_argument("--user-state", type=Path, default=None, help="Post-snapshot user-state.json to merge")
    parser.add_argument("--allow-tight-space", action="store_true", help="Proceed even if free space < 2.2x input")
    parser.add_argument("--json", action="store_true", help="Emit JSON report")
    args = parser.parse_args()

    rep = optimize_database(
        input_path=args.input,
        output_path=args.output,
        user_state_path=args.user_state,
        allow_tight_space=args.allow_tight_space,
    )
    if args.json:
        print(json.dumps(asdict(rep), indent=2))
    else:
        print(
            f"Optimized {args.input.name} -> {args.output.name} in {rep.elapsed_sec}s | "
            f"size {rep.input_bytes} -> {rep.output_bytes} bytes | merged={rep.duplicates_merged} | "
            f"accounts={rep.xtream_accounts_harvested} | integrity={rep.integrity_check} fk_issues={rep.foreign_key_issues}"
        )
    return 0 if rep.integrity_check.lower() == "ok" and rep.foreign_key_issues == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
