alter table chats add column client_integration_id text;

create unique index client_requests_rest_turn_unique on client_requests(request_id) where kind = 'rest.turn';

create table client_rest_deliveries (
    thread_id uuid primary key references agent_executions(id) on delete cascade,
    turn_id uuid not null,
    bound_at timestamptz not null default clock_timestamp(),
    next_attempt_at timestamptz not null default clock_timestamp(),
    attempts integer not null default 0,
    acknowledged boolean not null default false
);

create index client_rest_deliveries_pending_idx
on client_rest_deliveries(next_attempt_at)
where not acknowledged;
