#!/usr/bin/env bash
set -u

directory=/panel-connections
secret=/panel-connection-secrets/master
child=

write_revision() {
    printf '%s\n' "$2" > "$directory/$1.tmp" &&
        mv -f "$directory/$1.tmp" "$directory/$1"
}

rm -f "$directory/applied"
if [[ -n "${SOUZ_LLM_CONFIG_FILE:-}" ]]; then
    write_revision applied external || exit 1
    exec /app/bin/backend "$@"
fi

read_revision() {
    local revision=base
    if [[ -f "$directory/$1" ]]; then
        read -r revision < "$directory/$1"
    fi
    printf '%s' "$revision"
}

remove_superseded_revisions() {
    local previous next
    [[ -f "$directory/$1/parent" ]] || return 0
    read -r previous < "$directory/$1/parent"
    while [[ "$previous" =~ ^[a-f0-9]{32}$ && "$previous" != "$1" ]]; do
        [[ "$previous" != "$(read_revision current)" ]] || break
        next=base
        if [[ -f "$directory/$previous/parent" ]]; then
            read -r next < "$directory/$previous/parent"
        fi
        rm -rf -- "$directory/$previous" || break
        previous="$next"
    done
}

start_backend() {
    local revision="$1"
    shift
    if [[ "$revision" != base ]]; then
        [[ "$revision" =~ ^[a-f0-9]{32}$ ]] || exit 1
        local folder="$directory/$revision" file name nonce key master
        export SOUZ_LLM_CONFIG_FILE="$folder/models.json"
        shopt -s nullglob
        for file in "$folder"/PANEL_MODEL_KEY_*.enc; do
            name="${file##*/}"
            name="${name%.enc}"
            [[ "$name" =~ ^PANEL_MODEL_KEY_[a-f0-9]{32}$ ]] || exit 1
            read -r nonce < "$file"
            [[ "$nonce" =~ ^[a-f0-9]{32}$ ]] || exit 1
            master=$(cat "$secret") || exit 1
            [[ "$master" =~ ^[a-f0-9]{64}$ ]] || exit 1
            key=$(printf '%s-%s\n' "$master" "$nonce" | openssl enc -d -aes-256-cbc -nosalt -pbkdf2 -iter 100000 -md sha256 -a -in <(tail -n +2 "$file") -pass stdin) || exit 1
            [[ -n "$key" ]] || exit 1
            export "$name=$key"
        done
    fi
    exec /app/bin/backend "$@"
}

stop_backend() {
    [[ -n "$child" ]] || return 0
    kill -TERM "$child" 2>/dev/null || true
    for _ in {1..10}; do
        kill -0 "$child" 2>/dev/null || break
        sleep 0.5
    done
    kill -KILL "$child" 2>/dev/null || true
    wait "$child" 2>/dev/null || true
    child=
}

trap 'rm -f "$directory/applied"; stop_backend; exit 0' TERM INT
revision=$(read_revision current)
previous=$(read_revision stable)
while true; do
    start_backend "$revision" "$@" &
    child=$!
    if [[ "$revision" == "$previous" ]]; then
        deadline=$((SECONDS + 90))
    else
        deadline=$((SECONDS + 60))
    fi
    while kill -0 "$child" 2>/dev/null; do
        if curl --max-time 1 -fsS -o /dev/null http://127.0.0.1:8080/ready 2>/dev/null; then
            write_revision stable "$revision" && write_revision applied "$revision" || { stop_backend; exit 1; }
            if [[ "$(read_revision failed)" == "$revision" ]]; then
                rm -f "$directory/failed"
            fi
            remove_superseded_revisions "$revision"
            wait "$child"
            status=$?
            rm -f "$directory/applied"
            exit "$status"
        fi
        if (( SECONDS >= deadline )); then
            echo "Backend readiness deadline exceeded" >&2
            break
        fi
        sleep 0.5
    done
    stop_backend
    [[ "$revision" != "$previous" ]] || exit 1
    write_revision failed "$revision" || exit 1
    revision="$previous"
done
