-- qits-3379: platform-owned IMAGE_BUILD leases. Counted in MB of release memory like RELEASE
-- (never in slots), carrying a structured imageBuild specification and reporting the built digest.
alter table lease add column image_build jsonb;
alter table lease add column digest text;

alter table lease drop constraint lease_slot_type_check;
alter table lease add constraint lease_slot_type_check
    check (slot_type in ('CI', 'WORKSPACE', 'DESK', 'AGENT', 'RELEASE', 'IMAGE_BUILD'));

alter table warm_image drop constraint warm_image_slot_type_check;
alter table warm_image add constraint warm_image_slot_type_check
    check (slot_type in ('CI', 'WORKSPACE', 'DESK', 'AGENT', 'RELEASE', 'IMAGE_BUILD'));

alter table lease drop constraint ck_lease_release_memory;
alter table lease add constraint ck_lease_release_memory check (
    (slot_type in ('RELEASE', 'IMAGE_BUILD') and release_memory is not null and release_memory >= 0)
    or (slot_type not in ('RELEASE', 'IMAGE_BUILD') and release_memory is null));

alter table lease add constraint ck_lease_image_build check (
    (slot_type = 'IMAGE_BUILD' and image_build is not null)
    or (slot_type <> 'IMAGE_BUILD' and image_build is null));
