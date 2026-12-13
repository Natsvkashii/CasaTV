"""Disposable SQLite workload. Never opens or modifies a production database."""
import argparse, hashlib, json, os, sqlite3, tempfile, time
from pathlib import Path

def bench(root, n):
    sample = root/'sample.json'
    meta = json.loads(sample.read_text()) if sample.exists() else []
    if not meta:
        meta = [dict(name=f'Network {i}', country='IT', categories=['News']) for i in range(1000)]
    print('metadata',len(meta),'from sample' if sample.exists() else 'synthetic',flush=True)
    start=time.monotonic()
    def mark(stage):
        nonlocal start
        elapsed=time.monotonic()-start
        print(stage,round(elapsed,2),'s',flush=True)
        start=time.monotonic()
    def data():
        for i in range(n):
            k=i%(n*3//4)
            j=i//(n*3//4)
            row=meta[k%len(meta)]
            url=f'https://test.invalid/live/u{j}/p{j}/{k}.ts'
            yield ('m3u-'+hashlib.sha1(url.encode()).hexdigest()[:16],url,row['name'],row.get('country'),(row.get('categories') or [''])[0],i+1,j)
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        db=sqlite3.connect(Path(tmp)/'test.db')
        db.executescript('''
        PRAGMA auto_vacuum=FULL;
        PRAGMA cache_size=-524288;
        CREATE TABLE channels(id TEXT PRIMARY KEY,url TEXT,name TEXT,country TEXT,category TEXT,number INTEGER,playlist INTEGER);
        CREATE TABLE links(playlist,channel TEXT,pos INTEGER, PRIMARY KEY(playlist,channel));
        CREATE TABLE accounts(scheme,host,user,password,PRIMARY KEY(host,user,password));
        CREATE TABLE favorites(id TEXT PRIMARY KEY);
        ''')
        db.executemany('INSERT INTO channels VALUES(?,?,?,?,?,?,?)',data())
        db.executescript('''
        INSERT INTO links SELECT playlist,id,number FROM channels;
        INSERT INTO favorites SELECT id FROM channels ORDER BY rowid DESC LIMIT 1;
        CREATE INDEX by_channel ON links(channel);
        CREATE INDEX by_number ON channels(number);
        CREATE INDEX by_name ON channels(name COLLATE NOCASE,number);
        CREATE INDEX by_category ON channels(category,number);
        CREATE INDEX by_country ON channels(country,number);
        ''')
        mark('fixture')
        db.execute('CREATE TABLE seen(k TEXT PRIMARY KEY, id TEXT) WITHOUT ROWID')
        db.execute('CREATE TABLE replacements(id TEXT PRIMARY KEY, target TEXT) WITHOUT ROWID')
        for first in range(0,n,10000):
            rows=db.execute('SELECT id,url FROM channels WHERE rowid>? AND rowid<=?',(first,first+10000)).fetchall()
            keys=[]
            accounts=set()
            for cid,url in rows:
                scheme,_,host,kind,user,password,tail=url.split('/')
                accounts.add((scheme,host,user,password))
                keys.append((f'{scheme}//{host}/{kind}/{tail}',cid))
            db.executemany('INSERT OR IGNORE INTO accounts VALUES(?,?,?,?)',accounts)
            db.executemany('INSERT OR IGNORE INTO seen VALUES(?,?)',keys)
            db.executemany('INSERT INTO replacements SELECT ?2,id FROM seen WHERE k=?1 AND id!=?2 AND NOT EXISTS(SELECT 1 FROM favorites WHERE id=?2)',keys)
            db.commit()
        mark('scan')
        db.executescript('''
        BEGIN;
        INSERT OR IGNORE INTO links SELECT l.playlist,r.target,l.pos FROM replacements r CROSS JOIN links l ON l.channel=r.id;
        DELETE FROM links WHERE channel IN (SELECT id FROM replacements);
        DELETE FROM channels WHERE id IN (SELECT id FROM replacements);
        COMMIT;
        DROP TABLE seen;
        DROP TABLE replacements;
        ''')
        mark('merge')
        db.execute('VACUUM')
        mark('vacuum')
        def scalar(sql):return db.execute(sql).fetchone()[0]
        assert scalar('PRAGMA integrity_check')=='ok'
        assert scalar('SELECT COUNT(*) FROM accounts')==2
        assert scalar('SELECT COUNT(*) FROM favorites JOIN channels USING(id)')==1
        assert scalar('SELECT COUNT(*) FROM links JOIN channels ON channel=id')==n
        assert scalar('SELECT COUNT(*) FROM channels')==n*3//4+1
        mark('verify')
        print('rows',n,'merged',n-n*3//4-1,'links',n,'OK',flush=True)
        db.close()

if __name__=='__main__':
    os.umask(0o077)
    parser=argparse.ArgumentParser()
    parser.add_argument('--rows',type=int,default=1000000)
    args=parser.parse_args()
    root=Path('backups/catalog')
    root.mkdir(exist_ok=True,parents=True)
    bench(root,args.rows)
