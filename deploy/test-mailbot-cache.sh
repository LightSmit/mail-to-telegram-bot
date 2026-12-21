#!/usr/bin/env bash
# No daemon needed. All Docker and disk queries go to local fixtures.
set -euo pipefail
cd "$(dirname "$0")"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export work
sed 's|^state=/var/lib/mailbot-cache$|state="$work"|' mailbot-cache.sh > "$work/check.sh"
grep -q '^state="$work"$' "$work/check.sh"
cat > "$work/docker" <<'STUB'
#!/usr/bin/env bash
set -eu
[[ $DOCKER_HOST == unix:///var/run/docker.sock ]]
case "$*" in
    "info --format {{.DockerRootDir}}") echo "$work";;
    "builder prune --help") echo "$options";;
    "builder prune --force --all --filter until=24h "*) echo "$*" >> "$work/calls"; exit "${result:-0}";;
    *) exit 92;;
esac
STUB
cat > "$work/df" <<'STUB'
#!/usr/bin/env bash
echo "$space"
STUB
chmod 700 "$work/docker" "$work/df"
export PATH="$work:$PATH"
[[ $(command -v docker) == "$work/docker" && $(command -v df) == "$work/df" ]]
export options="--reserved-space --max-used-space"
export space="799 201"
run_check() { bash "$work/check.sh" "$@" >/dev/null; }
run_check --apply
space="800 200"
run_check --check
run_check
if run_check --invalid 2>/dev/null; then exit 1; fi
if options=unsupported run_check --apply 2>/dev/null; then exit 1; fi
if space=broken run_check --apply 2>/dev/null; then exit 1; fi
[[ ! -e $work/calls ]]
run_check --apply
run_check --apply
[[ $(wc -l < "$work/calls") == 1 ]]
grep -q -- '--reserved-space 2GB --max-used-space 2GB$' "$work/calls"
touch -d '25 hours ago' "$work/last-run"
export options=--keep-storage
if result=1 run_check --apply; then exit 1; fi
run_check --apply
[[ $(wc -l < "$work/calls") == 3 ]]
grep -q -- '--keep-storage 2GB$' "$work/calls"
echo 'Cache policy tests passed.'
