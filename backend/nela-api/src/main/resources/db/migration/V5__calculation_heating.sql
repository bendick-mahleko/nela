-- Stage 6: draft calculation, heating results, CO2 figures and acknowledged hints (CA-01 to CA-08).
-- Expand only: new columns are nullable or have defaults, and cost.key_type loses NOT NULL.

-- A cost without a key blocks finalising but not calculating (BR-09); costs from the ERIKA intake
-- (Stage 9) arrive without one.
ALTER TABLE cost ALTER COLUMN key_type DROP NOT NULL;
ALTER TABLE cost ALTER COLUMN key_type DROP DEFAULT;

-- CO2 figures as the fuel supplier states them on the invoice (CA-06), the prepayment surcharge
-- (CA-08), and the hints the landlord has read ("CODE|subject").
ALTER TABLE period ADD COLUMN co2_cost           numeric(11,2) CHECK (co2_cost >= 0);
ALTER TABLE period ADD COLUMN co2_emissions_kg   numeric(13,2) CHECK (co2_emissions_kg >= 0);
ALTER TABLE period ADD COLUMN surcharge_percent  numeric(5,2)  NOT NULL DEFAULT 0 CHECK (surcharge_percent >= 0);
ALTER TABLE period ADD COLUMN heating_provider   text;
ALTER TABLE period ADD COLUMN acknowledged_hints text[]        NOT NULL DEFAULT '{}';

-- Heating and hot-water results of a metering service (CA-04): one line per unit, or per tenancy
-- when the meters were read at a tenant change. Replaced as a whole when saved.
CREATE TABLE heating_result (
    id          uuid          PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id  uuid          NOT NULL REFERENCES account (id),
    period_id   uuid          NOT NULL REFERENCES period (id) ON DELETE CASCADE,
    unit_id     uuid          NOT NULL REFERENCES unit (id) ON DELETE CASCADE,
    tenancy_id  uuid          REFERENCES tenancy (id) ON DELETE CASCADE,
    heating     numeric(11,2) NOT NULL CHECK (heating >= 0),
    hot_water   numeric(11,2) NOT NULL DEFAULT 0 CHECK (hot_water >= 0),
    position    integer       NOT NULL
);
CREATE INDEX heating_result_account_idx ON heating_result (account_id, period_id, position);
ALTER TABLE heating_result ENABLE ROW LEVEL SECURITY;
ALTER TABLE heating_result FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON heating_result
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());
