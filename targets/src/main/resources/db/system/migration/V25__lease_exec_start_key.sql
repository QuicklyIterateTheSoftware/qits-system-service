-- qits-3601: a caller's key for a command's start. A start repeated with it (after a timeout or a
-- restart of the caller) finds the command the first one started instead of starting another.
alter table lease_exec add column start_key text;
create unique index ux_lease_exec_start_key on lease_exec (lease_id, start_key)
    where start_key is not null;
