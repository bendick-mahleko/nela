-- Stage 7: finalised statements, documents and delivery (UC-08, UC-09, OD-01 to OD-05, NF-06).
-- A finalised statement can't be changed: the app role has no UPDATE or DELETE on the statement
-- tables (design decision N5). Delivery is an append-only event log. Account deletion (Stage 8) runs
-- as nela_owner.

-- Sender, bank details and options printed on the letters; one row per account.
CREATE TABLE statement_settings (
    account_id      uuid        PRIMARY KEY REFERENCES account (id),
    sender_name     text        NOT NULL,
    street          text        NOT NULL,
    postal_code     text        NOT NULL,
    city            text        NOT NULL,
    email           text,
    phone           text,
    iban            text,
    account_holder  text,
    bank_name       text,
    trace_appendix  boolean     NOT NULL DEFAULT false,
    version         integer     NOT NULL DEFAULT 1,
    updated_at      timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE statement_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE statement_settings FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON statement_settings
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- A frozen statement version of a period: the engine input and the result as shown, with the
-- engine, rule-set and template versions and the sender details at the time (N5, NF-06).
CREATE TABLE statement_version (
    id                uuid        PRIMARY KEY,
    account_id        uuid        NOT NULL REFERENCES account (id),
    period_id         uuid        NOT NULL REFERENCES period (id),
    number            integer     NOT NULL CHECK (number >= 1),
    corrects          uuid        REFERENCES statement_version (id),
    input_snapshot    json        NOT NULL,  -- json, not jsonb: the exact text the content hash covers
    input_hash        text        NOT NULL,
    result_view       json        NOT NULL,
    result_hash       text        NOT NULL,
    content_hash      text        NOT NULL,
    engine_version    text        NOT NULL,
    rule_set_version  text        NOT NULL,
    template_version  text        NOT NULL,
    sender            jsonb       NOT NULL,
    property_address  jsonb       NOT NULL,
    trace_appendix    boolean     NOT NULL,
    finalised_by      uuid        NOT NULL REFERENCES app_user (id),
    finalised_at      timestamptz NOT NULL,
    UNIQUE (period_id, number)
);
CREATE INDEX statement_version_account_idx ON statement_version (account_id, period_id, number);

-- One tenant's part of a version, with the address and email at the time of finalising.
CREATE TABLE tenant_statement (
    id            uuid          PRIMARY KEY,
    account_id    uuid          NOT NULL REFERENCES account (id),
    version_id    uuid          NOT NULL REFERENCES statement_version (id),
    tenancy_id    uuid          NOT NULL,
    position      integer       NOT NULL,
    unit_name     text          NOT NULL,
    tenant_names  text[]        NOT NULL,
    address       text,
    email         text,
    balance       numeric(11,2) NOT NULL,
    UNIQUE (version_id, tenancy_id)
);
CREATE INDEX tenant_statement_account_idx ON tenant_statement (account_id, version_id, position);

-- PDFs and the CSV of a version, stored write-once under acc/<account>/<sha256>.
CREATE TABLE statement_document (
    id                   uuid        PRIMARY KEY,
    account_id           uuid        NOT NULL REFERENCES account (id),
    version_id           uuid        NOT NULL REFERENCES statement_version (id),
    tenant_statement_id  uuid        REFERENCES tenant_statement (id),
    kind                 text        NOT NULL CHECK (kind IN ('TENANT', 'LANDLORD_SUMMARY', 'LANDLORD_CSV', 'PRINT_BUNDLE')),
    file_name            text        NOT NULL,
    media_type           text        NOT NULL,
    storage_key          text        NOT NULL,
    sha256               text        NOT NULL,
    size                 bigint      NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX statement_document_once ON statement_document (version_id, kind, coalesce(tenant_statement_id, '00000000-0000-0000-0000-000000000000'));
CREATE INDEX statement_document_account_idx ON statement_document (account_id, version_id);

-- Delivery per tenant (OD-04): queued, sent, delivered or bounced by email; posted or handed over.
CREATE TABLE delivery_event (
    id                   uuid        PRIMARY KEY,
    account_id           uuid        NOT NULL REFERENCES account (id),
    tenant_statement_id  uuid        NOT NULL REFERENCES tenant_statement (id),
    channel              text        NOT NULL CHECK (channel IN ('EMAIL', 'POST', 'HAND')),
    status               text        NOT NULL CHECK (status IN ('QUEUED', 'SENT', 'DELIVERED', 'BOUNCED', 'HANDED_OVER')),
    occurred_on          date        NOT NULL,
    message_id           text,
    created_by           uuid        REFERENCES app_user (id),
    created_at           timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX delivery_event_account_idx ON delivery_event (account_id, tenant_statement_id, created_at);
CREATE INDEX delivery_event_message_idx ON delivery_event (message_id) WHERE message_id IS NOT NULL;

ALTER TABLE statement_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE statement_version FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON statement_version
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());
ALTER TABLE tenant_statement ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_statement FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON tenant_statement
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());
ALTER TABLE statement_document ENABLE ROW LEVEL SECURITY;
ALTER TABLE statement_document FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON statement_document
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());
-- RLS for the app role; not forced for the owner, because delivery_account_by_message (owned by
-- nela_owner) must find one row across accounts. TenancyDatabaseIT lists it with this reason.
ALTER TABLE delivery_event ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON delivery_event
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Frozen means frozen: the app may only read and insert.
REVOKE UPDATE, DELETE, TRUNCATE ON statement_version, tenant_statement, statement_document, delivery_event FROM nela_app;

-- The mail provider's webhook names a message id, not an account. This finds the account of exactly
-- that message across accounts (SECURITY DEFINER), so the event can then be written under RLS.
CREATE FUNCTION delivery_account_by_message(p_message_id text)
    RETURNS TABLE (account_id uuid, tenant_statement_id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = nela, pg_temp
    AS $$ SELECT d.account_id, d.tenant_statement_id FROM delivery_event d
          WHERE d.message_id = p_message_id AND d.status = 'SENT' LIMIT 1 $$;
REVOKE ALL ON FUNCTION delivery_account_by_message(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION delivery_account_by_message(text) TO nela_app;
