-- Company asset ledger: metadata only. The source modules keep the bodies.

CREATE TABLE asset_item (
  company_id         VARCHAR(64)    NOT NULL,
  id                 VARCHAR(64)    NOT NULL,
  kind               VARCHAR(32)    NOT NULL,
  source_id          VARCHAR(128)   NOT NULL,
  title              VARCHAR(500)   NOT NULL,
  layer              VARCHAR(16)    NOT NULL,
  project_id         VARCHAR(64),
  owner_user_id      VARCHAR(64),
  steward_user_id    VARCHAR(64),
  status             VARCHAR(16)    NOT NULL,
  source_updated_at  TIMESTAMPTZ(3),
  extra_json         TEXT,
  use_count          INTEGER        NOT NULL DEFAULT 0,
  last_used_at       TIMESTAMPTZ(3),
  created_at         TIMESTAMPTZ(3) NOT NULL,
  updated_at         TIMESTAMPTZ(3) NOT NULL,
  PRIMARY KEY (company_id, id),
  UNIQUE (company_id, kind, source_id)
);
CREATE INDEX idx_asset_item_kind ON asset_item (company_id, kind, status);
CREATE INDEX idx_asset_item_owner ON asset_item (company_id, owner_user_id);
CREATE INDEX idx_asset_item_project ON asset_item (company_id, project_id);
CREATE INDEX idx_asset_item_layer ON asset_item (company_id, layer);

CREATE TABLE asset_sync_state (
  company_id          VARCHAR(64)    NOT NULL PRIMARY KEY,
  last_full_at        TIMESTAMPTZ(3),
  last_reconcile_at   TIMESTAMPTZ(3),
  last_error          TEXT
);

ALTER TABLE asset_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE asset_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant ON asset_item
  USING      (company_id = current_setting('app.company_id', true))
  WITH CHECK (company_id = current_setting('app.company_id', true));

ALTER TABLE asset_sync_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE asset_sync_state FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant ON asset_sync_state
  USING      (company_id = current_setting('app.company_id', true))
  WITH CHECK (company_id = current_setting('app.company_id', true));
