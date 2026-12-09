-- qits-3545: the repository a RELEASE lease is for, in the lease's own project. The runner mounts
-- its objects from the node git mirror into the lease, read-only.
alter table lease add column repository text;
