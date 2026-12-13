"""Run the terminal SQLite queries against a disposable seven-day history."""
import re
import sqlite3
import unittest
from pathlib import Path

source = (Path(__file__).resolve().parents[1] / 'main/java/it/casatv/server/core/ActivityLog.kt').read_text()


class ActivityLogTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.execute(re.search(r'"""(CREATE TABLE IF NOT EXISTS events.*?)"""', source, re.S)[1])
        self.db.executemany(re.search(r'"(INSERT INTO events[^"]+)"', source)[1], [
            (i, 'ERROR' if i % 2 else 'INFO', 'Import', f'Lotto #{i}') for i in range(205)
        ])

    def page(self, before=None, errors=False, query=None):
        where = re.search(r'StringBuilder\("([^"]+)"', source)[1]
        args = [1]
        for condition, value in zip(re.findall(r'where.append\("([^"]+)"', source), [before, errors, query]):
            if value:
                where += condition
                if '?' in condition:
                    args.append(value)
        sql = re.search(r'"(SELECT id,ts,level,area,message FROM events [^"]+)"', source)[1]
        return self.db.execute(sql.replace('$where', where), args).fetchall()

    def test_retention_boundary(self):
        self.assertIn('7L * 24 * 3600 * 1000', source)
        self.assertIn('System.currentTimeMillis()-WEEK', source)
        predicate = re.search(r'db.delete\("events","([^"]+)"', source)[1]
        self.db.execute('DELETE FROM events WHERE ' + predicate, [1])
        self.assertEqual(self.db.execute('SELECT min(ts),count(*) FROM events').fetchone(), (1,204))

    def test_filter_search_and_pagination(self):
        first = self.page()
        second = self.page(before=first[-1][0])
        self.assertEqual(len(first), 100)
        self.assertEqual(first[-1][0] - 1, second[0][0])
        self.assertEqual([r[1] for r in self.page(errors=True, query='LOTTO #203')], [203])
        self.assertEqual(self.page(query="%' OR 1=1 --"), [])
        self.assertEqual(self.page(before=3)[0][1], 1)


if __name__ == '__main__':
    unittest.main()
