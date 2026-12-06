-- A node mirror's cache can be reset on demand (qits-3021): POST
-- /system/api/targets/{id}/node-mirror/reset drops it on the target's node — the mirror container
-- and its state volume — and, while the option is on, the runner starts the mirror again from a
-- fresh clone. Asked whether the option is on or off; turning the option off never deletes it.
--
-- A reset is pulled, not pushed: the node may be offline when it is asked. So the row keeps a
-- generation per option, raised by each ask, and every ack carries it (nodeMirrorResets); the
-- runner resets when it sees one newer than the one it last applied, and remembers that outside the
-- volume it deletes. 0 is "never asked", and an ack leaves the key out then.
--
-- target: node_mirror_git_reset_generation, the git mirror's; node_mirror_git_reset_at, when it was
-- last raised, null while never. One pair per option as the artifacts (qits-3004) and image
-- (qits-3005) options land.
alter table target add column node_mirror_git_reset_generation bigint not null default 0;
alter table target add column node_mirror_git_reset_at timestamptz;
