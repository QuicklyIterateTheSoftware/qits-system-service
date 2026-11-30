-- A target shows its host's available memory, swap and memory pressure (qits-2844). The runner's
-- container reads the host's /proc/meminfo and /proc/pressure/memory, so these are the physical
-- host's figures: what tells an operator the host is swapping, which MemTotal and the OOM counters
-- never did. Shown only; placement does not read them.
--
-- target: as the runner last reported them (node.memoryAvailableBytes, swapTotalBytes,
-- swapFreeBytes, memoryPressureFullAvg300 — /proc/pressure/memory full avg300, 0 to 100); null
-- before a runner reported them, or from a runner too old to.
alter table target add column memory_available_bytes bigint;
alter table target add column swap_total_bytes bigint;
alter table target add column swap_free_bytes bigint;
alter table target add column memory_pressure_full_avg300 double precision;
