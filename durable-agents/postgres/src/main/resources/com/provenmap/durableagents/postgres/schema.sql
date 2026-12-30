-- Tables for the runtime on Postgres. Safe to run more than once.
-- The first three are the tables of pekko-persistence-r2dbc 1.2; the last is the payload store.

CREATE TABLE IF NOT EXISTS event_journal(
  slice INT NOT NULL,
  entity_type VARCHAR(255) NOT NULL,
  persistence_id VARCHAR(255) NOT NULL,
  seq_nr BIGINT NOT NULL,
  db_timestamp timestamp with time zone NOT NULL,
  event_ser_id INTEGER NOT NULL,
  event_ser_manifest VARCHAR(255) NOT NULL,
  event_payload BYTEA NOT NULL,
  deleted BOOLEAN DEFAULT FALSE NOT NULL,
  writer VARCHAR(255) NOT NULL,
  adapter_manifest VARCHAR(255),
  tags TEXT ARRAY,
  meta_ser_id INTEGER,
  meta_ser_manifest VARCHAR(255),
  meta_payload BYTEA,
  PRIMARY KEY(persistence_id, seq_nr)
);

CREATE INDEX IF NOT EXISTS event_journal_slice_idx ON event_journal(slice, entity_type, db_timestamp, seq_nr);

CREATE TABLE IF NOT EXISTS snapshot(
  slice INT NOT NULL,
  entity_type VARCHAR(255) NOT NULL,
  persistence_id VARCHAR(255) NOT NULL,
  seq_nr BIGINT NOT NULL,
  write_timestamp BIGINT NOT NULL,
  ser_id INTEGER NOT NULL,
  ser_manifest VARCHAR(255) NOT NULL,
  snapshot BYTEA NOT NULL,
  meta_ser_id INTEGER,
  meta_ser_manifest VARCHAR(255),
  meta_payload BYTEA,
  PRIMARY KEY(persistence_id)
);

CREATE TABLE IF NOT EXISTS durable_state (
  slice INT NOT NULL,
  entity_type VARCHAR(255) NOT NULL,
  persistence_id VARCHAR(255) NOT NULL,
  revision BIGINT NOT NULL,
  db_timestamp timestamp with time zone NOT NULL,
  state_ser_id INTEGER NOT NULL,
  state_ser_manifest VARCHAR(255),
  state_payload BYTEA NOT NULL,
  tags TEXT ARRAY,
  PRIMARY KEY(persistence_id, revision)
);

CREATE INDEX IF NOT EXISTS durable_state_slice_idx ON durable_state(slice, entity_type, db_timestamp, revision);

-- Free text that can hold personal data. Events hold only the id and a hash.
-- Erasing a subject deletes its rows; the journal is left as it is.
CREATE TABLE IF NOT EXISTS durable_agents_payload(
  id VARCHAR(64) NOT NULL PRIMARY KEY,
  subject_id VARCHAR(255),
  body JSONB NOT NULL,
  created_at timestamp with time zone NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS durable_agents_payload_subject_idx ON durable_agents_payload(subject_id) WHERE subject_id IS NOT NULL;

-- The simple start's guard: one row, naming the instance that runs on this database and until when.
CREATE TABLE IF NOT EXISTS durable_agents_owner(
  id INT NOT NULL PRIMARY KEY,
  owner VARCHAR(64) NOT NULL,
  holder VARCHAR(512) NOT NULL,
  expires_at timestamp with time zone NOT NULL
);

-- The simple start with clustering: one row for each running node, with its cluster address and a heartbeat.
-- Nodes find each other here.
CREATE TABLE IF NOT EXISTS durable_agents_node(
  address VARCHAR(255) NOT NULL PRIMARY KEY,
  node_id VARCHAR(64) NOT NULL,
  holder VARCHAR(512) NOT NULL,
  registered_at timestamp with time zone NOT NULL,
  heartbeat_at timestamp with time zone NOT NULL
);
