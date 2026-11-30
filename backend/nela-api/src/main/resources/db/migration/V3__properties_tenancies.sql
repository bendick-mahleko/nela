-- Stage 4: properties, units, tenancies and prepayments (PT-01 to PT-04, UC-01, UC-02).
-- Every table carries account_id itself, so RLS needs no join; the identity of the parent is
-- checked by the foreign keys and, because RLS limits every insert to the current account,
-- a row can never point to another account's parent.

CREATE TABLE property (
    id                    uuid          PRIMARY KEY,
    account_id            uuid          NOT NULL REFERENCES account (id),
    street                text          NOT NULL,
    postal_code           text          NOT NULL,
    city                  text          NOT NULL,
    total_living_area     numeric(11,2) NOT NULL CHECK (total_living_area >= 0),
    heating_type          text,
    energy_source         text,
    heating_installed_on  date,
    version               integer       NOT NULL DEFAULT 0,
    created_at            timestamptz   NOT NULL DEFAULT now(),
    updated_at            timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX property_account_idx ON property (account_id);
ALTER TABLE property ENABLE ROW LEVEL SECURITY;
ALTER TABLE property FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON property
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

CREATE TABLE unit (
    id               uuid          PRIMARY KEY,
    account_id       uuid          NOT NULL REFERENCES account (id),
    property_id      uuid          NOT NULL REFERENCES property (id),
    position         integer       NOT NULL,
    name             text          NOT NULL,
    floor            text,
    living_area      numeric(11,2) NOT NULL CHECK (living_area >= 0),
    occupants        integer       NOT NULL CHECK (occupants >= 0),
    ownership_share  numeric(13,4) CHECK (ownership_share >= 0),
    custom_keys      jsonb         NOT NULL DEFAULT '{}',
    version          integer       NOT NULL DEFAULT 0,
    created_at       timestamptz   NOT NULL DEFAULT now(),
    updated_at       timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX unit_account_idx ON unit (account_id, property_id, position);
ALTER TABLE unit ENABLE ROW LEVEL SECURITY;
ALTER TABLE unit FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON unit
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

CREATE TABLE tenancy (
    id                      uuid        PRIMARY KEY,
    account_id              uuid        NOT NULL REFERENCES account (id),
    unit_id                 uuid        NOT NULL REFERENCES unit (id),
    tenant_names            text[]      NOT NULL CHECK (cardinality(tenant_names) >= 1),
    correspondence_address  text,
    email                   text,
    start_date              date        NOT NULL,
    end_date                date,
    occupants               integer     CHECK (occupants >= 0),
    agreed_items            text[],     -- NULL = all BetrKV items (PT-04)
    version                 integer     NOT NULL DEFAULT 0,
    created_at              timestamptz NOT NULL DEFAULT now(),
    updated_at              timestamptz NOT NULL DEFAULT now(),
    CHECK (end_date IS NULL OR end_date >= start_date),
    -- PT-03: two tenancies in one unit may follow each other but never overlap.
    CONSTRAINT tenancy_no_overlap EXCLUDE USING gist (
        unit_id WITH =,
        daterange(start_date, end_date, '[]') WITH &&
    )
);
CREATE INDEX tenancy_account_idx ON tenancy (account_id, unit_id, start_date);
ALTER TABLE tenancy ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenancy FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON tenancy
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- Monthly prepayments valid from a date until the next entry (CR-06).
CREATE TABLE prepayment (
    account_id       uuid          NOT NULL REFERENCES account (id),
    tenancy_id       uuid          NOT NULL REFERENCES tenancy (id) ON DELETE CASCADE,
    valid_from       date          NOT NULL,
    operating_costs  numeric(11,2) NOT NULL CHECK (operating_costs >= 0),
    heating          numeric(11,2) NOT NULL CHECK (heating >= 0),
    PRIMARY KEY (tenancy_id, valid_from)
);
CREATE INDEX prepayment_account_idx ON prepayment (account_id, tenancy_id);
ALTER TABLE prepayment ENABLE ROW LEVEL SECURITY;
ALTER TABLE prepayment FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON prepayment
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());
