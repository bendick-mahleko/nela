-- Stage 5: statement periods, receipts and cost lines (CE-01 to CE-06, UC-03).

-- A statement period of a property (Software Design §5). The rule set is fixed when the period is
-- created, chosen by its end date (N4); finalising (Stage 7) freezes everything else.
CREATE TABLE period (
    id                uuid        PRIMARY KEY,
    account_id        uuid        NOT NULL REFERENCES account (id),
    property_id       uuid        NOT NULL REFERENCES property (id),
    date_from         date        NOT NULL,
    date_to           date        NOT NULL,
    rule_set_version  text        NOT NULL,
    state             text        NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT', 'FINAL', 'SENT')),
    version           integer     NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CHECK (date_to >= date_from),
    -- One property can't have two periods covering the same day.
    CONSTRAINT period_no_overlap EXCLUDE USING gist (
        property_id WITH =,
        daterange(date_from, date_to, '[]') WITH &&
    )
);
CREATE INDEX period_account_idx ON period (account_id, property_id, date_from);
ALTER TABLE period ENABLE ROW LEVEL SECURITY;
ALTER TABLE period FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON period
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- A receipt file (CE-02). The browser uploads to upload/<account>/<id> (quarantine); the worker
-- scans it, stores it under acc/<account>/<sha256> and reads e-invoices with invoice-core.
CREATE TABLE receipt (
    id            uuid        PRIMARY KEY,
    account_id    uuid        NOT NULL REFERENCES account (id),
    file_name     text        NOT NULL,
    media_type    text        NOT NULL,
    size          bigint      NOT NULL CHECK (size > 0),
    upload_key    text        NOT NULL,
    state         text        NOT NULL DEFAULT 'AWAITING_FILE'
                              CHECK (state IN ('AWAITING_FILE', 'RECEIVED', 'READY', 'REJECTED')),
    reason        text,       -- INFECTED, FILE_MISSING, SIZE_MISMATCH, UNSUPPORTED_TYPE
    sha256        text,
    storage_key   text,
    duplicate_of  uuid        REFERENCES receipt (id),
    parsed        jsonb,      -- pre-fill values read from an e-invoice; never the whole invoice
    created_by    uuid        NOT NULL REFERENCES app_user (id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    processed_at  timestamptz
);
CREATE INDEX receipt_account_idx ON receipt (account_id, created_at);
CREATE INDEX receipt_sha_idx ON receipt (account_id, sha256) WHERE sha256 IS NOT NULL;
ALTER TABLE receipt ENABLE ROW LEVEL SECURITY;
ALTER TABLE receipt FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON receipt
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- One cost line (CE-01 to CE-05). Amounts in euros with cents; the engine spreads and allocates.
CREATE TABLE cost (
    id               uuid          PRIMARY KEY,
    account_id       uuid          NOT NULL REFERENCES account (id),
    period_id        uuid          NOT NULL REFERENCES period (id),
    category         text          NOT NULL,
    description      text          NOT NULL,
    supplier         text,
    cost_date        date,
    amount           numeric(11,2) NOT NULL CHECK (amount >= 0),
    passable_amount  numeric(11,2) NOT NULL CHECK (passable_amount >= 0 AND passable_amount <= amount),
    labour_amount    numeric(11,2) NOT NULL DEFAULT 0 CHECK (labour_amount >= 0 AND labour_amount <= passable_amount),
    labour_type      text          CHECK (labour_type IN ('HOUSEHOLD_SERVICES', 'TRADES')),
    billed_from      date,
    billed_to        date,
    key_type         text          NOT NULL DEFAULT 'LIVING_AREA'
                                   CHECK (key_type IN ('LIVING_AREA', 'OCCUPANTS', 'UNITS', 'OWNERSHIP_SHARE', 'CUSTOM', 'CONSUMPTION')),
    key_name         text,         -- name of a custom key
    key_values       jsonb,        -- consumption per tenancy or vacancy (Stage 6)
    receipt_id       uuid          REFERENCES receipt (id),
    source           text          NOT NULL DEFAULT 'MANUAL' CHECK (source IN ('MANUAL', 'ERIKA', 'OCR')),
    version          integer       NOT NULL DEFAULT 0,
    created_at       timestamptz   NOT NULL DEFAULT now(),
    updated_at       timestamptz   NOT NULL DEFAULT now(),
    CHECK ((billed_from IS NULL) = (billed_to IS NULL)),
    CHECK (billed_to IS NULL OR billed_to >= billed_from),
    CHECK (labour_amount = 0 OR labour_type IS NOT NULL)
);
CREATE INDEX cost_account_idx ON cost (account_id, period_id);
ALTER TABLE cost ENABLE ROW LEVEL SECURITY;
ALTER TABLE cost FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON cost
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());
