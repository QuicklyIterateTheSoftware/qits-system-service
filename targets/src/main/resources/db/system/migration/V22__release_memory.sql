-- The RELEASE slot type (qits-3371): qits-release's steps. A target offers release memory, counted
-- in MB (docker's m: 1 MB = 1048576 bytes), not slots. A RELEASE lease takes the MB it asks for;
-- one that asks for 0 is a checkout or dependency step, which takes none and runs under a small
-- fixed limit instead.
--
-- target: max_release_memory, the release memory it offers in MB; null offers none. Placement holds
-- the whole figure back from the target's memory for every other lease, like the node reserve.
alter table target add column max_release_memory int;
alter table target add constraint ck_target_release_memory check (
    max_release_memory is null or max_release_memory >= 0);

-- lease: release_memory, the MB a RELEASE lease takes; null on every other type.
alter table lease add column release_memory int;
alter table lease add constraint ck_lease_release_memory check (
    (slot_type = 'RELEASE' and release_memory is not null and release_memory >= 0)
    or (slot_type <> 'RELEASE' and release_memory is null));

-- lease and warm_image: RELEASE is a slot type their checks admit.
alter table lease drop constraint lease_slot_type_check;
alter table lease add constraint lease_slot_type_check
    check (slot_type in ('CI', 'WORKSPACE', 'DESK', 'AGENT', 'RELEASE'));
alter table warm_image drop constraint warm_image_slot_type_check;
alter table warm_image add constraint warm_image_slot_type_check
    check (slot_type in ('CI', 'WORKSPACE', 'DESK', 'AGENT', 'RELEASE'));
