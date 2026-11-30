-- A target may carry its own node memory reserve (qits-2844). qits.system.targets.node-memory-reserve
-- (2g) is what a node's own processes keep — the kernel, docker, the runner — and it is one figure
-- for every target. Target localhost is the platform host itself: the platform's swarm services run
-- there beside its leases, uncapped, and the global reserve does not cover them, so placement granted
-- leases the host could not hold and it swapped.
--
-- target: the bytes placement holds back on this target instead of the global reserve; null is the
-- global. Set and cleared by an operator through PATCH /system/api/targets/{id} (nodeMemoryReserve).
alter table target add column node_memory_reserve_bytes bigint;
