#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
[[ $(id -u) == 0 ]] || { echo 'Run as root' >&2; exit 1; }
command -v flock >/dev/null
bash -n mailbot-cache.sh
bash test-mailbot-cache.sh
bash mailbot-cache.sh --check
systemd-analyze verify ./mailbot-cache.service ./mailbot-cache.timer
install -D -m 0755 mailbot-cache.sh /usr/local/libexec/mailbot-cache.sh
install -m 0644 mailbot-cache.service mailbot-cache.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now mailbot-cache.timer
systemctl list-timers --all mailbot-cache.timer
