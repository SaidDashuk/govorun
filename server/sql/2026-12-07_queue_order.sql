ALTER TABLE govorun_queue ADD COLUMN ordinal BIGINT NOT NULL DEFAULT 0;
CREATE INDEX govorun_delivery ON govorun_queue(recipient,ordinal);
