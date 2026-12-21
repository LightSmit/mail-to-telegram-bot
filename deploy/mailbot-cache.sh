#!/usr/bin/env bash
# Managed by mailbot-cache.timer on a local Docker Engine host.
set -euo pipefail
export LC_ALL=C
mode=${1:---check}
if [[ $# -gt 1 || ( $mode != --check && $mode != --apply ) ]]; then
    echo 'Usage: bash deploy/mailbot-cache.sh [--check|--apply]' >&2
    exit 2
fi
# Pin the local daemon and its default builder. Never follow a remote Docker context.
unset DOCKER_CONTEXT BUILDX_BUILDER BUILDKIT_HOST DOCKER_TLS_VERIFY DOCKER_CERT_PATH
export DOCKER_HOST=unix:///var/run/docker.sock
root=$(docker info --format '{{.DockerRootDir}}')
[[ $root == /* && -d $root ]] || { echo 'Cannot determine local Docker data directory' >&2; exit 1; }
read -r used avail < <(df -B1 --output=used,avail -- "$root" | tail -n 1)
[[ $used =~ ^[0-9]+$ && $avail =~ ^[0-9]+$ ]] || exit 1
(( used + avail > 0 )) || exit 1
# Compare exact byte counts. df -h rounds percentages up.
echo "Docker filesystem usage $((100 * used / (used + avail)))% (threshold 80%)"
help=$(docker builder prune --help)
if [[ $help == *--max-used-space* && $help == *--reserved-space* ]]; then
    limits=(--reserved-space 2GB --max-used-space 2GB)
elif [[ $help == *--keep-storage* ]]; then
    limits=(--keep-storage 2GB)
else
    echo 'No supported builder cache limit. Cleanup skipped.' >&2
    exit 1
fi
if (( used * 5 < (used + avail) * 4 )); then
    echo 'Below threshold. No cleanup needed.'
    exit 0
fi
if [[ $mode == --check ]]; then
    echo 'Threshold reached. Check mode only, nothing removed.'
    exit 0
fi
# Protect recent cache and limit repeated maintenance on a persistently full disk.
state=/var/lib/mailbot-cache
[[ -d $state && ! -L $state ]] || { echo 'Use mailbot-cache.service to apply' >&2; exit 1; }
exec 9>"$state/lock"
flock -n 9 || exit 0
if [[ -f $state/last-run ]] && (( $(date +%s) - $(stat -c %Y "$state/last-run") < 86400 )); then
    echo 'Previous cleanup was less than 24h ago.'
    exit 0
fi
docker builder prune --force --all --filter until=24h "${limits[@]}"
touch "$state/last-run"
