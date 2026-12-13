"""SQLite contract checks for the Android dedupe statements. No device needed."""
from pathlib import Path
import re
import sqlite3
import tempfile
import unittest

core = Path(__file__).resolve().parents[1] / 'main/java/it/casatv/server/core'
source = (core / 'ServerDatabase.kt').read_text()
index = (core / 'MirrorIndex.kt').read_text()


class MirrorSqlTest(unittest.TestCase):
    def test_live_winner_and_score_ties(self):
        db = sqlite3.connect(':memory:')
        db.execute(re.search(r'"(CREATE TABLE best[^"]+)"', source)[1])
        insert = re.search(r'"(INSERT OR IGNORE INTO best [^"]+)"', source)[1]
        update = re.search(r'"""(UPDATE best SET .*?)"""', source, re.S)[1]
        for key, channel, score, num in [('a','x',3,1), ('b','b',5,1), ('a','y',2,4),
                                         ('a','win',2,3), ('a','tie',2,3), ('a','lose',7,2)]:
            db.execute(insert, (key,channel,score,num))
            db.execute(update, (channel,score,num,key))
            db.commit()
        self.assertEqual(db.execute('SELECT * FROM best ORDER BY k').fetchall(),
                         [('a','win',2,3,5),('b','b',5,1,1)])
        db.close()

    def test_refresh_publish_and_rollback(self):
        db = sqlite3.connect(':memory:')
        db.executescript("""
            CREATE TABLE playlist_channels(playlist_id,channel_id,position,PRIMARY KEY(playlist_id,channel_id));
            INSERT INTO playlist_channels VALUES ('p','a',1),('p','b',2),('q','b',5);
        """)
        ddl = re.search(r'"""(CREATE TABLE refresh_links.*?)"""', source, re.S)[1]
        db.execute(ddl)
        db.executemany("INSERT INTO refresh_links VALUES ('p',?,?)", [('a',3),('c',4)])
        db.commit()
        publish = source.split('fun publishRefresh')[1].split('fun endRefresh')[0]
        remove, replace = re.findall(r'"""(.*?)"""', publish, re.S)
        db.execute(remove, ('p',))
        db.execute(replace)
        self.assertEqual(db.execute('SELECT * FROM playlist_channels ORDER BY 1,2').fetchall(),
                         [('p','a',3), ('p','c',4), ('q','b',5)])
        db.rollback()
        self.assertEqual(db.execute('SELECT * FROM playlist_channels ORDER BY 1,2').fetchall(),
                         [('p','a',1), ('p','b',2), ('q','b',5)])
        db.close()

    def test_resume_after_250000_distinct_keys(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'index.db'
            db = sqlite3.connect(path)
            for ddl in re.findall(r'"(CREATE TABLE IF NOT EXISTS [^"]+)"', index):
                db.execute(ddl)
            db.executemany('INSERT INTO mirrors VALUES (?,?)',
                           ((str(i), str(i)) for i in range(250001)))
            db.execute('INSERT OR REPLACE INTO progress VALUES(1,?)', (250001,))
            db.commit()
            db.close()
            db = sqlite3.connect(path)
            self.assertEqual(db.execute('SELECT MAX(lastRow) FROM progress').fetchone(), (250001,))
            query = re.search(r'"(SELECT k,channel FROM mirrors [^"]+)"', index)[1]
            self.assertEqual(db.execute(query.replace('$args', '?'), ('0',)).fetchone(), ('0', '0'))
            db.close()

    def test_favorite_orphan_and_playlist_transfer(self):
        db = sqlite3.connect(':memory:')
        db.executescript("""
            PRAGMA auto_vacuum=FULL;
            CREATE TABLE channels(id TEXT PRIMARY KEY);
            CREATE TABLE playlist_channels(playlist_id,channel_id,position,PRIMARY KEY(playlist_id,channel_id));
            CREATE TABLE profile_library(item_id,favorite);
            INSERT INTO channels VALUES ('a'),('b'),('favorite'),('orphan');
            INSERT INTO profile_library VALUES ('favorite',1);
            INSERT INTO playlist_channels VALUES ('p','a',3),('p','b',8),('q','b',9);
        """)
        query = re.search(r'"""(SELECT id FROM channels WHERE id IN .*?)"""', source, re.S)[1]
        query = query.replace('$marks', '?,?,?,?')
        for mode, expected in [('0', {'orphan'}), ('1', {'a', 'b', 'orphan'})]:
            rows = db.execute(query, ('a', 'b', 'favorite', 'orphan', mode))
            self.assertEqual({r[0] for r in rows}, expected)
        transfer = re.search(r'(INSERT OR IGNORE INTO playlist_channels \(playlist_id, channel_id, position\)\s+SELECT playlist_id, \?, position FROM playlist_channels WHERE channel_id = \?)', source)[1]
        db.execute(transfer, ('a', 'b'))
        db.execute("DELETE FROM playlist_channels WHERE channel_id='b'")
        self.assertEqual(db.execute('SELECT * FROM playlist_channels ORDER BY 1').fetchall(),
                         [('p', 'a', 3), ('q', 'a', 9)])
        db.rollback()
        self.assertEqual(db.execute('SELECT COUNT(*) FROM playlist_channels').fetchone(), (3,))
        db.close()


if __name__ == '__main__':
    unittest.main()
