-- A target whose runner does not start the leases it is granted is fed no more of them (qits-3565).
-- A GRANTED lease its runner has said nothing about past `qits.system.leases.granted-deadline` is
-- nudged (its estate again, and a health check); one still silent `granted-grace` after that is
-- settled — queued again elsewhere without a work key, FAILED with one — and, when the nudge went to
-- the connection still serving, the target is quarantined first. That settlement is recorded here,
-- in the quarantine's own transaction: the lease, when it was granted, and when it was settled. The
-- gating `starts` health check keeps the target quarantined until `unstarted_lease_at +
-- healthcheck.starts.cooloff` has passed.
alter table target add column unstarted_lease_id uuid;
alter table target add column unstarted_lease_granted_at timestamptz;
alter table target add column unstarted_lease_at timestamptz;
