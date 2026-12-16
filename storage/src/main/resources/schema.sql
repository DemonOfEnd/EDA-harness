CREATE TABLE projects(
    id TEXT PRIMARY KEY, head TEXT, seq INTEGER NOT NULL DEFAULT 0,
    CHECK ((head IS NULL AND seq=0) OR (head IS NOT NULL AND seq>0)),
    FOREIGN KEY(id,head) REFERENCES revisions(project,hash) DEFERRABLE INITIALLY DEFERRED
);
-- statement
CREATE TABLE objects(hash TEXT PRIMARY KEY CHECK(length(hash)=64), bytes INTEGER NOT NULL CHECK(bytes>=0)) WITHOUT ROWID;
-- statement
CREATE TABLE refs(
    project TEXT NOT NULL REFERENCES projects(id), owner TEXT NOT NULL, name TEXT NOT NULL,
    hash TEXT NOT NULL REFERENCES objects(hash), PRIMARY KEY(project,owner,name)
) WITHOUT ROWID;
-- statement
CREATE INDEX refs_hash ON refs(hash,project);
-- statement
CREATE TABLE revisions(
    project TEXT NOT NULL REFERENCES projects(id), hash TEXT NOT NULL REFERENCES objects(hash),
    seq INTEGER NOT NULL, parent TEXT, manifest TEXT NOT NULL REFERENCES objects(hash),
    proof TEXT NOT NULL REFERENCES objects(hash), created INTEGER NOT NULL,
    PRIMARY KEY(project,hash), UNIQUE(project,seq), FOREIGN KEY(project,parent) REFERENCES revisions(project,hash)
) WITHOUT ROWID;
-- statement
CREATE TRIGGER revision_immutable BEFORE UPDATE ON revisions BEGIN SELECT RAISE(ABORT,'immutable revision'); END;
-- statement
CREATE TRIGGER revision_retained BEFORE DELETE ON revisions BEGIN SELECT RAISE(ABORT,'retained revision'); END;
-- statement
CREATE TABLE requests(
    project TEXT NOT NULL REFERENCES projects(id), token TEXT NOT NULL, request TEXT NOT NULL, base TEXT,
    state TEXT NOT NULL CHECK(state IN ('BUILDING','ABORTED','PUBLISHED','REJECTED')),
    result TEXT, proof TEXT, PRIMARY KEY(project,token)
) WITHOUT ROWID;
-- statement
CREATE TABLE checkpoints(
    project TEXT NOT NULL, name TEXT NOT NULL, revision TEXT NOT NULL,
    PRIMARY KEY(project,name), FOREIGN KEY(project,revision) REFERENCES revisions(project,hash)
) WITHOUT ROWID;
-- statement
CREATE TABLE proofs(
    project TEXT NOT NULL REFERENCES projects(id), hash TEXT NOT NULL REFERENCES objects(hash),
    revision TEXT NOT NULL REFERENCES objects(hash), policy TEXT NOT NULL, accepted INTEGER NOT NULL,
    mode TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(project,hash)
) WITHOUT ROWID;
-- statement
CREATE INDEX proofs_by_revision ON proofs(project,revision,created);
-- statement
CREATE TABLE audit(
    seq INTEGER PRIMARY KEY, at INTEGER NOT NULL, project TEXT NOT NULL, action TEXT NOT NULL,
    subject TEXT NOT NULL, previous TEXT NOT NULL, hash TEXT NOT NULL UNIQUE
);
-- statement
CREATE TRIGGER audit_no_update BEFORE UPDATE ON audit BEGIN SELECT RAISE(ABORT,'append only'); END;
-- statement
CREATE TRIGGER audit_no_delete BEFORE DELETE ON audit BEGIN SELECT RAISE(ABORT,'append only'); END;
-- statement
CREATE TABLE vertices(
    project TEXT NOT NULL, id TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER,
    kind TEXT NOT NULL, label TEXT NOT NULL, attributes TEXT NOT NULL,
    PRIMARY KEY(project,id,start), CHECK(stop IS NULL OR start<stop)
) WITHOUT ROWID;
-- statement
CREATE UNIQUE INDEX vertices_live ON vertices(project,id) WHERE stop IS NULL;
-- statement
CREATE INDEX vertices_kind ON vertices(project,kind,id,start,stop);
-- statement
CREATE TABLE edges(
    project TEXT NOT NULL, src TEXT NOT NULL, rel TEXT NOT NULL, dst TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER,
    PRIMARY KEY(project,src,rel,dst,start), CHECK(stop IS NULL OR start<stop)
) WITHOUT ROWID;
-- statement
CREATE UNIQUE INDEX edges_live ON edges(project,src,rel,dst) WHERE stop IS NULL;
-- statement
CREATE INDEX edges_reverse ON edges(project,dst,rel,src,start,stop);
-- statement
CREATE TABLE memory(
    id INTEGER PRIMARY KEY, project TEXT NOT NULL REFERENCES projects(id), kind TEXT NOT NULL,
    scope TEXT NOT NULL, technology TEXT NOT NULL, tech_version TEXT NOT NULL, trust TEXT NOT NULL,
    title TEXT NOT NULL, body TEXT NOT NULL, provenance TEXT NOT NULL REFERENCES objects(hash),
    updated INTEGER NOT NULL, UNIQUE(project,kind,scope,provenance,title)
);
-- statement
CREATE VIRTUAL TABLE memory_search USING fts5(title,body,tokenize='unicode61');
-- statement
CREATE TABLE tasks(
    id TEXT PRIMARY KEY, project TEXT NOT NULL REFERENCES projects(id), token TEXT NOT NULL,
    request TEXT NOT NULL, operation TEXT NOT NULL, args TEXT NOT NULL, base TEXT,
    state TEXT NOT NULL, progress INTEGER NOT NULL DEFAULT 0 CHECK(progress BETWEEN 0 AND 100),
    attempt INTEGER NOT NULL DEFAULT 0, retries INTEGER NOT NULL, ready_at INTEGER NOT NULL,
    created INTEGER NOT NULL, updated INTEGER NOT NULL, started INTEGER,
    result TEXT, diagnostic TEXT, checkpoint TEXT, resources TEXT, decision TEXT,
    UNIQUE(project,token), UNIQUE(project,id)
);
-- statement
CREATE INDEX task_queue ON tasks(state,ready_at,created);
-- statement
CREATE TABLE task_deps(
    project TEXT NOT NULL, task TEXT NOT NULL, prerequisite TEXT NOT NULL, CHECK(task<>prerequisite),
    PRIMARY KEY(task,prerequisite), FOREIGN KEY(project,task) REFERENCES tasks(project,id),
    FOREIGN KEY(project,prerequisite) REFERENCES tasks(project,id)
) WITHOUT ROWID;
-- statement
CREATE TABLE experiments(
    project TEXT NOT NULL REFERENCES projects(id), cache_key TEXT NOT NULL, revision TEXT NOT NULL,
    proof TEXT NOT NULL REFERENCES objects(hash), result TEXT NOT NULL REFERENCES objects(hash),
    PRIMARY KEY(project,cache_key)
) WITHOUT ROWID;
