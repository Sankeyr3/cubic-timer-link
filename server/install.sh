#!/bin/sh
# Installs or updates the server: sudo sh install.sh
set -eu
cd "$(dirname "$0")"
[ "$(id -u)" = 0 ] || { echo "Run it with sudo"; exit 1; }
/usr/bin/python3 -c 'import sys; sys.exit(sys.version_info < (3, 9))' || { echo "Python 3.9 or newer is needed"; exit 1; }
if ! systemctl is-active --quiet cubiclink && ss -tln | grep -q ':8870 '; then
    echo "Port 8870 is already in use. Change it in cubiclink.service"; exit 1
fi
install -D -m 644 cubiclink.py /opt/cubiclink/cubiclink.py
install -m 644 cubiclink.service /etc/systemd/system/cubiclink.service
systemctl daemon-reload
systemctl enable cubiclink
systemctl restart cubiclink
sleep 1
systemctl is-active cubiclink
