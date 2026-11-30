-- The platform files an issue itself when a harness sign-in is missing or dead (qits-2904):
-- issues/LoginIssues opens one at qits-projects per case and resolves it once the login reads
-- PRESENT again. One row per issue this service filed.
--
-- login_issue: the case is (subject, harness) — subject `target:<target id>` for a target whose
-- login probe reads ABSENT, `qits-egress` for the claude login qits-egress holds when it is dead.
-- No foreign key to target: a deleted target's open issue is resolved by the next pass, which reads
-- target_name for its reason. At most one open row per case: the partial unique index is what keeps a
-- second pass, or a racing one, from filing a second issue.
create table login_issue (
    id uuid primary key,
    subject text not null,
    harness text not null,
    target_id uuid,
    target_name text not null,
    issue text not null,
    opened_at timestamptz not null,
    resolved_at timestamptz,
    resolution text
);
create unique index login_issue_open on login_issue (subject, harness) where resolved_at is null;
