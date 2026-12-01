-- A target's slots total follows its memory and an operator's setting, not only its runner's hello
-- (qits-2940). The total was what QITS_SYSTEM_RUNNER_SLOTS said at install, and nothing the runner
-- reported about its memory ever moved it: the workstation said 6 where its memory holds three 6g CI
-- leases beside its builder, ws-proof said 8 where it holds five.
--
-- slots_total stays the EFFECTIVE total every reader places against: the smaller of slots_setting and
-- slots_by_memory where either is known, else slots_reported (else 0).
--
-- target: slots_reported, what the runner's last hello said (backfilled from slots_total, which was
-- exactly that); slots_setting, the ceiling an operator set through PATCH /system/api/targets/{id}
-- (slots), null is none; slots_by_memory, the most leases of one type the target's memory holds at
-- the last recalculation, null when it could not be derived (no memory reported, or no price).
alter table target add column slots_reported integer;
alter table target add column slots_setting integer;
alter table target add column slots_by_memory integer;
update target set slots_reported = slots_total;
