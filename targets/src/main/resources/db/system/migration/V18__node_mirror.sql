-- A target may keep a node mirror (qits-3003): a read-only git mirror its runner runs beside the
-- leases, which workspaces on that node clone and fetch from instead of qits-githost. An operator
-- turns it on through PATCH /system/api/targets/{id} (gitMirror); the runner learns it from its ack.
--
-- target: git_mirror, the option, off for every existing target; node_mirror_client_id and
-- node_mirror_client_secret, the qits-idp client commissioned for the mirror (kind node-mirror,
-- context the target's id) while the option is on, null while it is off.
--
-- The SECRET is stored, deliberately, the way qits-projects keeps an agent container's client
-- (agent_credential.client_secret): qits-idp answers a secret exactly once, and every ack — every
-- hello, every re-ack — has to hand the runner the same pair, or the mirror container's stamp would
-- move and replace it on each one. Its lifetime is the option's: turning it off empties both
-- columns (deleting the target drops them), and the client is given back after that commit; one
-- that could not be is reaped by TargetCommissionReconcile. It is read only to build the ack; no
-- view, log line or event carries it.
--
-- text, not varchar(n): the id and the secret are the issuer's to shape.
alter table target add column git_mirror boolean not null default false;
alter table target add column node_mirror_client_id text;
alter table target add column node_mirror_client_secret text;
