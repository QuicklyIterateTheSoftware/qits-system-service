-- qits-3601: qits-release runs a request's steps in one container, resizes its memory in place,
-- and does the work every request shares in one standing preparer per target.
--
-- lease: release_memory stays the MB GRANTED. release_memory_requested is a growth still waiting
-- for room, asked at release_memory_requested_at (its place in the queue); null when none.
-- memory_limit_bytes is the container's limit as its runner last reported it. role is PREPARER for
-- the standing preparer of a target, else null.
alter table lease add column release_memory_requested int;
alter table lease add column release_memory_requested_at timestamptz;
alter table lease add column memory_limit_bytes bigint;
alter table lease add column role text;
alter table lease add constraint ck_lease_release_memory_requested check (
    release_memory_requested is null
    or (slot_type = 'RELEASE' and release_memory_requested >= 0));
alter table lease add constraint ck_lease_role check (
    role is null or (role = 'PREPARER' and slot_type = 'RELEASE'));
create index ix_lease_growing on lease (state) where release_memory_requested is not null;

-- lease_exec: a command run in a RELEASE lease. Its environment's values are never stored: only
-- the keys, and whether one of them names a secret, which keeps its log withheld once the runner
-- that started it forgot the values.
create table lease_exec (
    id          uuid primary key,
    lease_id    uuid not null references lease (id) on delete cascade,
    work_key    text,
    argv        jsonb not null,
    env_keys    jsonb not null,
    secret_env  boolean not null,
    workdir     text,
    state       text not null check (state in ('RUNNING', 'EXITED', 'FAILED', 'CANCELLED')),
    exit_code   int,
    oom_killed  boolean,
    detail      text,
    created_at  timestamptz not null,
    started_at  timestamptz,
    ended_at    timestamptz
);
create index ix_lease_exec_lease on lease_exec (lease_id, created_at);

-- release_preparer: the one spec of every target's standing preparer, and the application that
-- owns them. One row or none.
create table release_preparer (
    id          int primary key check (id = 1),
    owner_app   text not null,
    spec        jsonb not null,
    spec_hash   text not null,
    updated_at  timestamptz not null
);
