-- Offline alarm: a site that has stopped sending data.
--
-- One limit per site, in minutes since the site's newest reading: past it the site is offline and
-- an OFFLINE alarm is raised, once per outage, cleared when data returns. It defaults to 10
-- minutes, and a null disables the check, the same convention as the other limits. It has its
-- own switch, defaulting to on, like the other kinds.
--
-- The DEFAULTs fill rows that already exist, so a site with a threshold row picks up the
-- defaults. A site with no row uses the application default, as before.
--
-- No change to the alarms table: OFFLINE fits in kind VARCHAR(32), and phase stays '' for it, so
-- the open-alarm index already allows at most one open offline alarm per site.
ALTER TABLE alarm_thresholds
    ADD COLUMN offline_after   DOUBLE PRECISION DEFAULT 10,
    ADD COLUMN offline_enabled BOOLEAN NOT NULL DEFAULT TRUE;
