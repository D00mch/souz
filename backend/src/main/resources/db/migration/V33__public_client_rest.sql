alter table chats add column client_integration_id text;

create unique index client_requests_rest_turn_unique on client_requests(request_id) where kind = 'rest.turn';

create table client_rest_deliveries (
    thread_id uuid primary key references agent_executions(id) on delete cascade,
    chat_id uuid not null references chats(id) on delete cascade,
    position bigint generated always as identity,
    request_key uuid not null,
    delivery_key uuid not null default gen_random_uuid(),
    bound_at timestamptz not null default clock_timestamp(),
    next_attempt_at timestamptz not null default clock_timestamp(),
    attempts integer not null default 0,
    pending boolean not null
);

create index client_rest_deliveries_pending_idx
on client_rest_deliveries(next_attempt_at)
where pending;

create index client_rest_deliveries_chat_idx on client_rest_deliveries(chat_id, position);
