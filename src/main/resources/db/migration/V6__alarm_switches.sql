-- Per-site switches for each alarm kind.
--
-- Switching a kind off stops it being judged for this site and closes whatever it had open.
-- The limit behind it is kept, so switching it back on restores the same limit.
--
-- Every switch defaults to on, which is also what a site with no threshold row gets. The
-- DEFAULT fills the rows that already exist, so nothing changes until someone switches one off.
ALTER TABLE alarm_thresholds
    ADD COLUMN over_power_enabled     BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN under_voltage_enabled  BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN phase_warning_enabled  BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN phase_critical_enabled BOOLEAN NOT NULL DEFAULT TRUE;
