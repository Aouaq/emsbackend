-- Phase balance: whether the three phase currents carry an even share of the load.
--
-- Each phase is compared with a third of the total, and its deviation is a percentage of that
-- third. Two windows per site: past the warning window a phase is out of balance, past the
-- critical window it is far out. Both default to 10 and 30 percent, and a null disables that
-- level, the same convention as the power and voltage limits.
--
-- The DEFAULT fills rows that already exist, so a site with a threshold row picks up the
-- defaults. A site with no row uses the application defaults, as before.
ALTER TABLE alarm_thresholds
    ADD COLUMN phase_warning_window  DOUBLE PRECISION DEFAULT 10,
    ADD COLUMN phase_critical_window DOUBLE PRECISION DEFAULT 30;

-- Which phase a phase-balance alarm concerns ("I1", "I2", "I3"); empty for every other kind.
--
-- Not nullable: the open-alarm index below treats two NULLs as distinct, so a nullable phase
-- would let one site hold the same alarm open twice.
ALTER TABLE alarms
    ADD COLUMN phase VARCHAR(4) NOT NULL DEFAULT '';

-- Widened from (access_key_id, kind) so each phase can hold its own open alarm. Existing rows
-- have phase '' and are unaffected: at most one open alarm per site, kind and phase still holds.
DROP INDEX uq_alarms_open;
CREATE UNIQUE INDEX uq_alarms_open ON alarms (access_key_id, kind, phase) WHERE cleared_at IS NULL;
