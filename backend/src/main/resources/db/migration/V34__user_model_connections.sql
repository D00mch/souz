create table user_model_connections (
    user_id text not null references users(id) on delete cascade,
    id uuid not null,
    alias text not null,
    base_url text not null,
    model_id text not null,
    disable_thinking boolean not null,
    encrypted_connection text not null,
    primary key (user_id, id),
    unique (user_id, alias)
);
