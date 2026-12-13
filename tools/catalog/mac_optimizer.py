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
import hashlib
import json
import os
import re
import shutil
import sqlite3
import sys
import time
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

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


def _count_rows(conn: sqlite3.Connection) -> Dict[str, int]:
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
        if _table_exists(conn, t):
            counts[t] = conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0]
        else:
            counts[t] = 0
    return counts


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
    required_bytes = int(input_bytes * 2.2)
    if not allow_tight_space and disk_free < required_bytes:
        raise RuntimeError(
            f"Insufficient free disk space on {output_path.parent}: "
            f"{disk_free / (1024**3):.1f} GiB free < {required_bytes / (1024**3):.1f} GiB recommended "
            "(pass --allow-tight-space to override)"
        )

    work_path = output_path.with_name(output_path.name + ".work")
    if work_path.exists():
        work_path.unlink()
    shutil.copy2(input_path, work_path)
    try:
        os.chmod(work_path, 0o600)
    except OSError:
        pass

    user_state = None
    if user_state_path is not None and user_state_path.exists():
        with user_state_path.open("r", encoding="utf-8") as fh:
            user_state = json.load(fh)

    conn = sqlite3.connect(str(work_path))
    conn.isolation_level = None
    try:
        conn.execute("PRAGMA temp_store = FILE")
        conn.execute("PRAGMA cache_size = -131072")  # 128 MiB cache on Mac
        conn.execute("PRAGMA synchronous = NORMAL")

        before_counts = _count_rows(conn)
        favs_before = conn.execute(
            "SELECT COUNT(*) FROM profile_library WHERE favorite = 1"
        ).fetchone()[0] if _table_exists(conn, "profile_library") else 0
        profs_before = before_counts["profiles"]

        _ensure_xtream_accounts_table(conn)

        protected_fav_ids: Set[str] = set()
        if _table_exists(conn, "profile_library"):
            for (iid,) in conn.execute("SELECT DISTINCT item_id FROM profile_library WHERE favorite = 1"):
                protected_fav_ids.add(iid)

        enabled_playlists: Set[str] = set()
        if _table_exists(conn, "playlists"):
            for (pid,) in conn.execute("SELECT id FROM playlists WHERE enabled = 1"):
                enabled_playlists.add(pid)

        conn.execute("DROP TABLE IF EXISTS _id_remap")
        conn.execute("CREATE TEMP TABLE _id_remap (old_id TEXT PRIMARY KEY, new_id TEXT NOT NULL)")

        mirror_winner_by_key: Dict[str, str] = {}
        mirror_winner_rank: Dict[str, Tuple[int, int, int, int, str]] = {}
        winner_url_to_cid: Dict[str, str] = {}
        harvested_creds: Dict[Tuple[str, str, str], Tuple[str, str, str, str, str]] = {}
        pending_remaps: List[Tuple[str, str, str]] = []  # (old_id, mirror_key, candidate_cid)

        cur = conn.execute(
            "SELECT id, url, content_type, playlist_id, COALESCE(tvg_id,''), COALESCE(logo,''), number FROM channels"
        )
        for cid, url, ct, pl_id, tvg_id, logo, num in cur:
            parsed = parse_xtream_url(url, ct or "live")
            if not parsed:
                continue
            scheme, host, _type_seg, user, pwd, mkey = parsed
            ckey = (host, user, pwd)
            if ckey not in harvested_creds:
                harvested_creds[ckey] = (host, scheme, user, pwd, pl_id or "")

            rank = (
                0 if cid in protected_fav_ids else 1,
                0 if pl_id in enabled_playlists else 1,
                0 if (tvg_id or logo) else 1,
                int(num or 0),
                cid,
            )
            prev_rank = mirror_winner_rank.get(mkey)
            if prev_rank is None or rank < prev_rank:
                prev_winner = mirror_winner_by_key.get(mkey)
                if prev_winner is not None:
                    pending_remaps.append((prev_winner, mkey, prev_winner))
                mirror_winner_by_key[mkey] = cid
                mirror_winner_rank[mkey] = rank
                winner_url_to_cid[mkey] = cid
            else:
                pending_remaps.append((cid, mkey, cid))

        now_sec = int(time.time())
        conn.execute("BEGIN")
        conn.executemany(
            """
            INSERT OR IGNORE INTO xtream_accounts(host, scheme, username, password, playlist_id, added_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            [(h, s, u, p, pid, now_sec) for (h, s, u, p, pid) in harvested_creds.values()],
        )

        final_remaps: List[Tuple[str, str]] = []
        for old_id, mkey, _ in pending_remaps:
            winner_id = mirror_winner_by_key[mkey]
            if old_id != winner_id:
                final_remaps.append((old_id, winner_id))

        if final_remaps:
            conn.executemany("INSERT OR IGNORE INTO _id_remap(old_id, new_id) VALUES (?, ?)", final_remaps)

            if _table_exists(conn, "playlist_channels"):
                conn.execute(
                    """
                    INSERT OR IGNORE INTO playlist_channels(playlist_id, channel_id, position)
                    SELECT pc.playlist_id, r.new_id, pc.position
                    FROM playlist_channels pc
                    JOIN _id_remap r ON r.old_id = pc.channel_id
                    """
                )
                conn.execute("DELETE FROM playlist_channels WHERE channel_id IN (SELECT old_id FROM _id_remap)")

            if _table_exists(conn, "profile_library"):
                # Merge duplicate profile_library entries before re-pointing
                rows_to_move = conn.execute(
                    """
                    SELECT pl.profile_id, r.new_id, pl.favorite, COALESCE(pl.last_played_at,0),
                           COALESCE(pl.watch_count,0), COALESCE(pl.position_ms,0), COALESCE(pl.duration_ms,0), COALESCE(pl.watched,0)
                    FROM profile_library pl
                    JOIN _id_remap r ON r.old_id = pl.item_id
                    """
                ).fetchall()
                for prof_id, new_id, fav, lpa, wc, pos_ms, dur_ms, watched in rows_to_move:
                    conn.execute(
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
                conn.execute("DELETE FROM profile_library WHERE item_id IN (SELECT old_id FROM _id_remap)")

            if _table_exists(conn, "watch_history"):
                conn.execute(
                    """
                    UPDATE watch_history
                    SET item_id = COALESCE((SELECT new_id FROM _id_remap WHERE old_id = watch_history.item_id), item_id)
                    WHERE item_id IN (SELECT old_id FROM _id_remap)
                    """
                )

            if _table_exists(conn, "live_canonical_map"):
                conn.execute("DELETE FROM live_canonical_map WHERE channel_id IN (SELECT old_id FROM _id_remap)")

            conn.execute("DELETE FROM channels WHERE id IN (SELECT old_id FROM _id_remap)")

        post_applied = 0
        if user_state is not None:
            post_applied = _merge_post_snapshot_user_state(conn, user_state, mirror_winner_by_key)

        conn.execute("COMMIT")

        # Update playlist channel counts cleanly inside transaction
        if _table_exists(conn, "playlists") and _table_exists(conn, "playlist_channels"):
            conn.execute("BEGIN")
            conn.execute(
                """
                UPDATE playlists SET channel_count = COALESCE(
                    (SELECT COUNT(*) FROM playlist_channels pc WHERE pc.playlist_id = playlists.id),
                    0
                )
                """
            )
            conn.execute("COMMIT")

        conn.execute("DROP TABLE IF EXISTS _id_remap")
        conn.execute("PRAGMA auto_vacuum = FULL")
        conn.execute("VACUUM")

        qc = conn.execute("PRAGMA integrity_check").fetchone()[0]
        fk_issues = len(conn.execute("PRAGMA foreign_key_check").fetchall())
        after_counts = _count_rows(conn)
        favs_after = conn.execute(
            "SELECT COUNT(*) FROM profile_library WHERE favorite = 1"
        ).fetchone()[0] if _table_exists(conn, "profile_library") else 0
        profs_after = after_counts["profiles"]
    finally:
        conn.close()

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
        duplicates_merged=len(final_remaps),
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
