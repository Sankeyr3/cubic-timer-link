#!/bin/sh
# Installs the cubiclink.py of the branch "server" of GitHub when it changes.
# Turn it on, once: sudo sh autoupdate.sh install     Turn it off: sudo sh autoupdate.sh remove
set -eu
URL=${CUBICLINK_UPDATE_URL:-https://raw.githubusercontent.com/Sankeyr3/cubic-timer-link/server/server/cubiclink.py}
APP=${CUBICLINK_APP:-/opt/cubiclink/cubiclink.py}
UNITS=/etc/systemd/system

healthy() {
    port=$(systemctl show -p Environment cubiclink | grep -o 'CUBICLINK_PORT=[0-9]*' | cut -d= -f2)
    for _ in 1 2 3 4 5 6 7 8 9 10; do
        sleep 1
        curl -fs -m 5 "http://127.0.0.1:${port:-8870}/" | grep -q '^Cubic Timer Link' && return 0
    done
    return 1
}

case "${1:-update}" in
install)
    [ "$(id -u)" = 0 ] || { echo "Run it with sudo"; exit 1; }
    [ -f "$APP" ] || { echo "Run install.sh first"; exit 1; }
    command -v curl > /dev/null || { echo "curl is needed"; exit 1; }
    install -m 755 "$0" /opt/cubiclink/autoupdate.sh
    cat > $UNITS/cubiclink-update.service <<'UNIT'
[Unit]
Description=Cubic Timer Link, update of the server
After=network-online.target

[Service]
Type=oneshot
ExecStart=/bin/sh /opt/cubiclink/autoupdate.sh
UNIT
    cat > $UNITS/cubiclink-update.timer <<'UNIT'
[Unit]
Description=Cubic Timer Link, looks for updates of the server

[Timer]
OnBootSec=5min
OnUnitActiveSec=5min

[Install]
WantedBy=timers.target
UNIT
    systemctl daemon-reload
    systemctl enable --now cubiclink-update.timer
    systemctl start cubiclink-update.service
    echo "Ready. To see what it does: journalctl -u cubiclink-update"
    ;;
remove)
    systemctl disable --now cubiclink-update.timer
    rm -f $UNITS/cubiclink-update.service $UNITS/cubiclink-update.timer /opt/cubiclink/autoupdate.sh
    systemctl daemon-reload
    ;;
update)
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    curl -fsS -m 30 -o "$tmp/new.py" "$URL"
    cmp -s "$tmp/new.py" "$APP" && exit 0
    # Something that failed before is not tried again until it changes.
    [ -f "$APP.failed" ] && cmp -s "$tmp/new.py" "$APP.failed" && exit 0
    # Only checks the syntax, it does not run it.
    /usr/bin/python3 -I -c 'import sys; compile(open(sys.argv[1], encoding="utf-8").read(), "cubiclink.py", "exec")' "$tmp/new.py"
    cp "$APP" "$tmp/old.py"
    install -m 644 "$tmp/new.py" "$APP"
    systemctl restart cubiclink || true
    if healthy; then
        rm -f "$APP.failed"
        echo "Updated"
    else
        install -m 644 "$tmp/new.py" "$APP.failed"
        install -m 644 "$tmp/old.py" "$APP"
        systemctl restart cubiclink
        echo "The new version does not work. The previous one is back"
        exit 1
    fi
    ;;
*)
    echo "Use: autoupdate.sh [install|remove|update]"; exit 1 ;;
esac
