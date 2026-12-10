-- FleetPilot 控制面 M1 建表语句（SQLite）
-- 与 PRD《M1-仿真集群与接入》第 7 节保持一致

CREATE TABLE IF NOT EXISTS node (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  kind        TEXT NOT NULL CHECK (kind IN ('CONTAINER','SIMULATED')),
  group_name  TEXT,
  env         TEXT,
  role        TEXT,
  host        TEXT,
  ssh_port    INTEGER,
  app_port    INTEGER,
  status      TEXT NOT NULL DEFAULT 'UNKNOWN',
  created_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS node_tag (
  node_id TEXT NOT NULL,
  tag     TEXT NOT NULL,
  PRIMARY KEY (node_id, tag)
);

CREATE TABLE IF NOT EXISTS snapshot (
  id             TEXT PRIMARY KEY,
  node_id        TEXT NOT NULL,
  collected_at   TEXT NOT NULL,
  reachable      INTEGER NOT NULL,
  cpu_pct        REAL,
  mem_used_mb    REAL,
  disk_used_pct  REAL,
  tomcat_state   TEXT,
  health_status  TEXT,
  http_code      INTEGER,
  resp_ms        INTEGER,
  error_count_5m INTEGER,
  warn_count_5m  INTEGER,
  collect_ms     INTEGER,
  raw_json       TEXT
);

CREATE INDEX IF NOT EXISTS idx_snapshot_node_time ON snapshot(node_id, collected_at DESC);

CREATE TABLE IF NOT EXISTS collect_task (
  id          TEXT PRIMARY KEY,
  selector    TEXT,
  status      TEXT,
  total       INTEGER,
  ok          INTEGER,
  failed      INTEGER,
  elapsed_ms  INTEGER,
  started_at  TEXT,
  finished_at TEXT
);

-- ===== M2 编排内核 =====

CREATE TABLE IF NOT EXISTS task (
  id              TEXT PRIMARY KEY,
  name            TEXT NOT NULL,
  action          TEXT NOT NULL,
  params_json     TEXT,
  target_selector TEXT,
  concurrency     INTEGER NOT NULL DEFAULT 5,
  timeout_ms      INTEGER NOT NULL DEFAULT 15000,
  failure_policy  TEXT NOT NULL DEFAULT 'BEST_EFFORT',
  status          TEXT NOT NULL DEFAULT 'DRAFT',
  created_by      TEXT,
  created_at      TEXT NOT NULL,
  approved_by     TEXT,
  approved_at     TEXT,
  parent_task_id  TEXT,
  plan_id         TEXT,
  -- 批准时看到的计划快照：审计证据，事后修改计划不影响已存记录
  plan_json       TEXT
);

CREATE TABLE IF NOT EXISTS node_execution (
  task_id       TEXT NOT NULL,
  node_id       TEXT NOT NULL,
  status        TEXT NOT NULL DEFAULT 'PENDING',
  attempt       INTEGER NOT NULL DEFAULT 0,
  started_at    TEXT,
  finished_at   TEXT,
  message       TEXT,
  before_json   TEXT,
  after_json    TEXT,
  rollback_hint TEXT,
  PRIMARY KEY (task_id, node_id)
);

CREATE TABLE IF NOT EXISTS audit_log (
  id         TEXT PRIMARY KEY,
  task_id    TEXT,
  actor      TEXT,
  event      TEXT,
  detail     TEXT,
  created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_exec_task_status ON node_execution(task_id, status);
CREATE INDEX IF NOT EXISTS idx_audit_task ON audit_log(task_id, created_at);
CREATE INDEX IF NOT EXISTS idx_task_status ON task(status, created_at DESC);

-- ===== M3 AI 诊断 =====

CREATE TABLE IF NOT EXISTS diagnosis (
  id             TEXT PRIMARY KEY,
  node_id        TEXT NOT NULL,
  degraded       INTEGER NOT NULL DEFAULT 0,
  degrade_reason TEXT,
  -- 根因枚举单独成列：评测要按类型聚合准确率，从 JSON 里现解析太笨
  root_cause     TEXT,
  confidence     REAL,
  grounded       INTEGER,
  provider       TEXT,
  tokens_in      INTEGER,
  tokens_out     INTEGER,
  elapsed_ms     INTEGER,
  report_json    TEXT,
  created_at     TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_diagnosis_node ON diagnosis(node_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_diagnosis_cause ON diagnosis(root_cause);
