-- The site-wide alarm switch: turns every alarm kind at a site off at once.
--
-- It sits above the per-kind switches. While it is off nothing at the site is judged, and what
-- was open closes. Each kind keeps its own switch underneath, so switching the site back on
-- restores exactly the kinds that were on before.
--
-- Defaults to on, which is also what a site with no threshold row gets, so nothing changes until
-- someone switches a site off.
ALTER TABLE alarm_thresholds
    ADD COLUMN alarms_enabled BOOLEAN NOT NULL DEFAULT TRUE;
