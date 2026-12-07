alter table orion_turn_deliveries add column destination_set_at timestamptz not null default clock_timestamp();
