-- Release 2 (build plan Stage 14, ADR 0017): the landlord's tax advisor (Steuerberater) joins an account
-- by invitation and only reads statements and cost lists. Expand only.
ALTER TABLE account_user DROP CONSTRAINT account_user_role_check;
ALTER TABLE account_user ADD CONSTRAINT account_user_role_check CHECK (role IN ('OWNER', 'HELPER', 'TAX_ADVISOR'));
ALTER TABLE invitation DROP CONSTRAINT invitation_role_check;
ALTER TABLE invitation ADD CONSTRAINT invitation_role_check CHECK (role IN ('HELPER', 'TAX_ADVISOR'));
