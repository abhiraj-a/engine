#!/bin/sh
# Runs before nginx starts (nginx image entrypoint hook): writes the Prometheus config from the
# environment and starts Prometheus in the background on localhost.
set -e
host() { echo "$1" | sed -E 's#^https?://##; s#/.*$##'; }
sed -e "s|__ADMIN_KEY__|${ENGINE_ADMIN_KEY}|" \
    -e "s|__GATEWAY__|$(host "$GATEWAY_URL")|" \
    -e "s|__SERVER_1__|$(host "$SERVER_1_URL")|" -e "s|__SERVER_2__|$(host "$SERVER_2_URL")|" \
    -e "s|__SERVER_3__|$(host "$SERVER_3_URL")|" -e "s|__SERVER_4__|$(host "$SERVER_4_URL")|" \
    -e "s|__ML__|$(host "$ML_URL")|" -e "s|__TRAFFIC__|$(host "$TRAFFIC_URL")|" \
    /etc/prometheus/prometheus.tmpl.yml > /tmp/prometheus.yml
/bin/prometheus --config.file=/tmp/prometheus.yml --storage.tsdb.path=/tmp/prom \
    --storage.tsdb.retention.time=1d --web.listen-address=127.0.0.1:9090 > /proc/1/fd/1 2>&1 &
