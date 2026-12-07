alter table chats add column last_client_device_id text, add column client_integration_id text;

-- Until all old replicas have been replaced, an old insert communicates legacy
-- integration membership by setting orion_device_id.
create function bind_legacy_rest_chat() returns trigger language plpgsql as $$
begin
    if new.client_integration_id is null and new.orion_device_id is not null then
        new.client_integration_id := 'legacy';
    end if;
    return new;
end;
$$;

create trigger chats_bind_legacy_rest_chat
before insert on chats for each row execute function bind_legacy_rest_chat();

update chats set client_integration_id = 'legacy' where orion_device_id is not null;

alter table chats drop constraint chats_user_id_request_id_key;
create unique index chats_user_id_request_id_key on chats (user_id, request_id)
where client_integration_id is null or client_integration_id = 'legacy';

create unique index chats_client_request_key on chats (user_id, request_id, client_integration_id)
where client_integration_id <> 'legacy';
