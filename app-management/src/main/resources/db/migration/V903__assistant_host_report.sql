-- One last acknowledgement per credential and authorized environment. Older SDKs leave no row.
CREATE TABLE app.assistant_host_report (
 credential_id bigint NOT NULL REFERENCES app.integration_credential(id),
 environment varchar(32) NOT NULL,
 app_version integer NOT NULL CHECK (app_version > 0),
 release_id varchar(64),
 experience_rev integer,
 sdk_version varchar(32) NOT NULL,
 reported_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY (credential_id, environment),
 CHECK ((release_id IS NULL) = (experience_rev IS NULL))
);
