-- A single simulated currency. Amounts are always whole minor units.
CREATE TABLE account (
    id bigint PRIMARY KEY CHECK (id > 0),
    opening_cents bigint NOT NULL CHECK (opening_cents >= 0),
    balance_cents bigint NOT NULL CHECK (balance_cents >= 0)
);

-- Account existence is a business outcome. An unknown account is a durable
-- rejection, so the request itself cannot have FKs to the accounts.
CREATE TABLE transfer_request (
    id uuid PRIMARY KEY,
    request_key varchar(96) NOT NULL UNIQUE,
    source_id bigint NOT NULL CHECK (source_id > 0),
    target_id bigint NOT NULL CHECK (target_id > 0),
    amount_cents bigint NOT NULL CHECK (amount_cents > 0),
    status text NOT NULL CHECK (status IN ('PENDING','POSTED','REJECTED')),
    reason text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (source_id <> target_id),
    CHECK ((status = 'REJECTED') = (reason IS NOT NULL))
);

CREATE TABLE posting (
    transfer_id uuid NOT NULL REFERENCES transfer_request(id),
    account_id bigint NOT NULL REFERENCES account(id),
    delta_cents bigint NOT NULL CHECK (delta_cents <> 0),
    PRIMARY KEY (transfer_id, account_id)
);
CREATE INDEX posting_account ON posting(account_id, transfer_id);

-- A posted transfer is its own event. Attempts is a monotonically increasing
-- fencing token, not a retry limit. Time comes from the database.
CREATE TABLE outbox (
    event_id uuid PRIMARY KEY REFERENCES transfer_request(id),
    attempts bigint NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    delivered_at timestamptz
);
CREATE INDEX outbox_due ON outbox(available_at, event_id) WHERE delivered_at IS NULL;

-- The example consumer lives in the same PostgreSQL instance but commits in
-- a different transaction. This also makes delivery failures easy to observe.
CREATE TABLE inbox (
    event_id uuid PRIMARY KEY REFERENCES outbox(event_id),
    applied_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE flow_projection (
    account_id bigint PRIMARY KEY REFERENCES account(id),
    net_cents numeric(38, 0) NOT NULL DEFAULT 0,
    events bigint NOT NULL DEFAULT 0 CHECK (events >= 0)
);

-- Reproducible synthetic starting state. There are no real financial accounts.
INSERT INTO account(id, opening_cents, balance_cents)
SELECT id, 100000, 100000 FROM generate_series(1, 16) AS id;
INSERT INTO flow_projection(account_id) SELECT id FROM account;

CREATE FUNCTION reject_history_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'immutable history in %', TG_TABLE_NAME USING ERRCODE='23514';
END;
$$;
CREATE TRIGGER immutable_posting BEFORE UPDATE OR DELETE ON posting
    FOR EACH ROW EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER immutable_inbox BEFORE UPDATE OR DELETE ON inbox
    FOR EACH ROW EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER retain_outbox BEFORE DELETE OR UPDATE OF event_id ON outbox
    FOR EACH ROW EXECUTE FUNCTION reject_history_change();

CREATE FUNCTION finalize_once() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status <> 'PENDING' OR NEW.status = 'PENDING'
        OR ROW(NEW.id, NEW.request_key, NEW.source_id, NEW.target_id, NEW.amount_cents, NEW.created_at)
        IS DISTINCT FROM
           ROW(OLD.id, OLD.request_key, OLD.source_id, OLD.target_id, OLD.amount_cents, OLD.created_at)
    THEN
        RAISE EXCEPTION 'invalid transfer transition' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_transfer BEFORE UPDATE OR DELETE ON transfer_request
    FOR EACH ROW EXECUTE FUNCTION finalize_once();

-- The constraint fires at COMMIT and reads the final state, including writes
-- made *after* the triggering statement. A half-transfer cannot be committed.
CREATE FUNCTION verify_bundle() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    key_id uuid;
    req transfer_request%ROWTYPE;
    legs integer;
    matched integer;
    emitted boolean;
BEGIN
    IF TG_TABLE_NAME = 'posting' THEN key_id := NEW.transfer_id;
    ELSIF TG_TABLE_NAME = 'outbox' THEN key_id := NEW.event_id;
    ELSE key_id := NEW.id;
    END IF;
    SELECT * INTO STRICT req FROM transfer_request WHERE id = key_id;
    SELECT count(*), count(*) FILTER (
        WHERE (account_id = req.source_id AND delta_cents = -req.amount_cents)
           OR (account_id = req.target_id AND delta_cents = req.amount_cents))
    INTO legs, matched FROM posting WHERE transfer_id = key_id;
    SELECT EXISTS (SELECT 1 FROM outbox WHERE event_id = key_id) INTO emitted;
    IF NOT ((req.status = 'POSTED' AND legs = 2 AND matched = 2 AND emitted)
         OR (req.status = 'REJECTED' AND legs = 0 AND NOT emitted)) THEN
        RAISE EXCEPTION 'invalid transfer bundle %', key_id USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER check_request_bundle AFTER INSERT ON transfer_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION verify_bundle();
CREATE CONSTRAINT TRIGGER check_posting_bundle AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION verify_bundle();
CREATE CONSTRAINT TRIGGER check_outbox_bundle AFTER INSERT ON outbox
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION verify_bundle();
