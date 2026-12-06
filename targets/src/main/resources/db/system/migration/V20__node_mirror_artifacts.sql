-- A node mirror can cache artifacts too (qits-3004): beside its git mirror (git_mirror, V18) a
-- target's node mirror may keep a read-through cache of qits-artifacts' registry and qits-mirror,
-- and the runner routes its leases' maven, npm and go reads through it while it is healthy. Set by
-- an operator (PATCH artifactsMirror), carried by every ack as nodeMirror.artifacts.
--
-- One container serves both options with one client: node_mirror_client_id/_secret (V18) is held
-- while either option is on and given back only when both are off.
--
-- target: artifacts_mirror, the option; node_mirror_artifacts_reset_generation and
-- node_mirror_artifacts_reset_at, its cache's reset (as V19 keeps the git mirror's): raised by POST
-- /system/api/targets/{id}/node-mirror/reset {"mirror": "artifacts"}, carried by every ack as
-- nodeMirrorResets.artifacts while above 0.
alter table target add column artifacts_mirror boolean not null default false;
alter table target add column node_mirror_artifacts_reset_generation bigint not null default 0;
alter table target add column node_mirror_artifacts_reset_at timestamptz;
