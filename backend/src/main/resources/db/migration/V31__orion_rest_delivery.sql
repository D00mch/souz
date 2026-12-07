alter table chats add column orion_device_id text;

create table orion_turn_deliveries (
    thread_id uuid primary key references agent_executions(id) on delete cascade,
    request_id text not null,
    mode text not null check (mode in ('event', 'tool')),
    attempts integer not null default 0,
    next_attempt_at timestamptz not null default clock_timestamp(),
    claim_id uuid,
    finished_at timestamptz
);

create index orion_turn_deliveries_pending_idx
on orion_turn_deliveries(next_attempt_at)
where finished_at is null;
