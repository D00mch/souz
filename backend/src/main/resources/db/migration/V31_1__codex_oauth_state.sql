create table codex_oauth_state (
  singleton boolean primary key default true check (singleton),
  state jsonb not null
);
