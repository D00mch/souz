#!/usr/bin/env bash
set -euo pipefail

if (( $# < 2 )); then
    printf 'Usage: bash admin-panel/install-skills.sh SKILLS_ZIP DOCKER_COMMAND [COMPOSE_OPTIONS...]\n' >&2
    exit 2
fi

archive=$1
shift
pack=$(mktemp)
trap 'rm -f -- "$pack"' EXIT

python - "$archive" "$pack" <<'PYTHON'
from collections import defaultdict
from io import BytesIO
from pathlib import PurePosixPath
import re
import stat
import sys
import tarfile
import zipfile

safe_segment = re.compile(r"[A-Za-z0-9._-]+")
extensions = set("cjs css csv html js json jsx md mjs py sh sql text toml ts tsx txt xml yaml yml zsh".split())
bundles = defaultdict(dict)
sizes = defaultdict(int)

with zipfile.ZipFile(sys.argv[1]) as archive:
    for entry in archive.infolist():
        if not entry.filename.startswith("skills/") or entry.is_dir():
            continue
        _, skill, *parts = entry.filename.split("/")
        if (
            not parts or len(skill) > 128
            or any(not safe_segment.fullmatch(part) or part in {".", ".."} for part in [skill, *parts])
            or skill.startswith(("mcp.", "plugin."))
            or stat.S_IFMT(entry.external_attr >> 16) not in {0, stat.S_IFREG}
            or PurePosixPath(parts[-1]).suffix.lower()[1:] not in extensions
        ):
            raise SystemExit(f"Unsupported archive entry: {entry.filename!r}")
        path = "/".join(parts)
        files = bundles[skill]
        sizes[skill] += entry.file_size
        if path in files or len(files) >= 64 or entry.file_size > 128 * 1024 or sizes[skill] > 512 * 1024:
            raise SystemExit(f"Duplicate entry or bundle limit exceeded: {entry.filename!r}")
        content = archive.read(entry)
        content.decode("utf-8")
        if b"\0" in content:
            raise SystemExit(f"Bundle includes non-text data: {entry.filename!r}")
        files[path] = content

if not bundles or any("SKILL.md" not in files for files in bundles.values()):
    raise SystemExit("Expected skills/<id>/SKILL.md for each bundle.")

with tarfile.open(sys.argv[2], "w") as target:
    for skill, files in sorted(bundles.items()):
        for path, content in sorted(files.items()):
            entry = tarfile.TarInfo(f"{skill}/{path}")
            entry.size = len(content)
            entry.mode = 0o644
            target.addfile(entry, BytesIO(content))
PYTHON

MSYS_NO_PATHCONV=1 "$@" exec -T backend bash -euc '
    if [[ "${SOUZ_SANDBOX_MODE:-local}" != local ]]; then
        printf "Install into the configured user sandboxes for Docker sandbox mode.\n" >&2
        exit 1
    fi
    state="$HOME/.local/state/souz"
    mkdir -p "$state/skills"
    staging=$(mktemp -d "$state/.skill-import.XXXXXX")
    trap '\''rm -rf -- "$staging"'\'' EXIT
    tar -xf - -C "$staging"
    for bundle in "$staging"/*; do
        target="$state/skills/${bundle##*/}"
        if [[ -e "$target" || -L "$target" ]]; then
            printf "Existing skill retained: %s\n" "${bundle##*/}"
        else
            mv -nT -- "$bundle" "$target"
        fi
    done
' < "$pack"
