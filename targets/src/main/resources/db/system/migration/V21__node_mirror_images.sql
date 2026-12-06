-- A node mirror can cache container images too (qits-3005): beside its git mirror (git_mirror, V18)
-- and its artifacts cache (artifacts_mirror, V20) a target's node mirror may keep a pull-through
-- cache of qits-artifacts' registry and qits-mirror's image mirror, which the node's builder
-- (buildkitd) lists first among its registry mirrors while the option is on. Only reads go through
-- it: image pushes still go straight to the registry. Set by an operator (PATCH imageMirror), carried
-- by every ack as nodeMirror.images.
--
-- One container serves every option with one client: node_mirror_client_id/_secret (V18) is held
-- while any option is on and given back only when all are off.
--
-- target: image_mirror, the option; node_mirror_images_reset_generation and
-- node_mirror_images_reset_at, its cache's reset (as V19 keeps the git mirror's and V20 the
-- artifacts cache's): raised by POST /system/api/targets/{id}/node-mirror/reset {"mirror":
-- "images"}, carried by every ack as nodeMirrorResets.images while above 0.
alter table target add column image_mirror boolean not null default false;
alter table target add column node_mirror_images_reset_generation bigint not null default 0;
alter table target add column node_mirror_images_reset_at timestamptz;
