#!/bin/sh
set -eu
umask 077
cd "$(dirname "$0")"
domain=${1:?DNS name}
address=${2:?public IPv4}
gateway=${3:?private reverse proxy gateway}
public=${4:-$domain}
case "$domain$address$gateway$public" in *[!A-Za-z0-9.-]*) exit 2;; esac
mkdir -p private/turn
if [ ! -f .env ]; then
  {
    echo "RTC_DOMAIN=$domain"
    echo "TURN_SECRET=$(openssl rand -hex 32)"
    echo "LIVEKIT_SECRET=$(openssl rand -hex 32)"
    echo "LIVEKIT_KEY=GV$(openssl rand -hex 10)"
  } > .env
fi
if grep -q '^RTC_PUBLIC=' .env; then sed -i "s/^RTC_PUBLIC=.*/RTC_PUBLIC=$public/" .env; else echo "RTC_PUBLIC=$public" >> .env; fi
. ./.env
test "$RTC_DOMAIN" = "$domain"
cat > private/livekit.yaml <<YAML
port: 7880
bind_addresses: ["$gateway","127.0.0.1"]
rtc:
  node_ip: "$address"
  use_external_ip: false
  udp_port: 7882
  tcp_port: 7881
  turn_servers:
    - host: "$public"
      port: 3478
      protocol: udp
      secret: "$TURN_SECRET"
    - host: "$public"
      port: 5349
      protocol: tls
      secret: "$TURN_SECRET"
keys:
  $LIVEKIT_KEY: "$LIVEKIT_SECRET"
room:
  max_participants: 64
  empty_timeout: 60
logging:
  level: warn
YAML
if [ "$public" != "$domain" ]; then sed -i '/^      secret: /,$ { /^    - host:/,/^      secret: /d; }' private/livekit.yaml; fi
cat > private/turn/turn.conf <<CONF
realm=$domain
listening-ip=$address
relay-ip=$address
listening-port=3478
tls-listening-port=5349
min-port=25000
max-port=25499
use-auth-secret
static-auth-secret=$TURN_SECRET
fingerprint
stale-nonce=600
no-cli
no-tcp-relay
no-multicast-peers
denied-peer-ip=0.0.0.0-255.255.255.255
allowed-peer-ip=$address
denied-peer-ip=::-ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff
user-quota=12
total-quota=400
max-bps=128000
bps-capacity=5000000
no-tlsv1
no-tlsv1_1
no-dtls
simple-log
log-file=stdout
no-stdout-log
pidfile=/tmp/turn.pid
CONF
if [ -s private/turn/tls.key ] && [ -s private/turn/tls.crt ]; then
  printf 'cert=/etc/govorun/tls.crt\npkey=/etc/govorun/tls.key\n' >> private/turn/turn.conf
else
  echo no-tls >> private/turn/turn.conf
fi
uid=$(docker run --rm --entrypoint id coturn/coturn@sha256:ccdbc51e6f072130b0fc9eebda21f8d026d0a25581746c52557e887818011a3f -u)
chown -R "$uid" private/turn
chmod 700 private/turn
chmod 600 private/turn/* .env private/livekit.yaml
chmod 644 authority.pem
