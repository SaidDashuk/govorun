CREATE TABLE IF NOT EXISTS govorun_archive (
    recipient VARCHAR(175) NOT NULL, sender VARCHAR(175) NOT NULL, rid CHAR(64) NOT NULL,
    frame VARCHAR(96) NOT NULL, body MEDIUMTEXT NOT NULL, attachment VARCHAR(96) NOT NULL,
    ordinal BIGINT NOT NULL, delivered INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(recipient,frame), KEY incoming(recipient,delivered,ordinal), KEY grants(rid,sender,attachment,recipient)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE TABLE IF NOT EXISTS govorun_parts (
    rid CHAR(64) NOT NULL, sender VARCHAR(175) NOT NULL, attachment VARCHAR(96) NOT NULL,
    part INTEGER NOT NULL, total INTEGER NOT NULL, body MEDIUMTEXT NOT NULL,
    PRIMARY KEY(rid,sender,attachment,part)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE TABLE IF NOT EXISTS govorun_preferences (
    device VARCHAR(175) PRIMARY KEY, body TEXT NOT NULL, revision BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE TABLE IF NOT EXISTS govorun_deleted (
    rid CHAR(64) PRIMARY KEY, removed BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
