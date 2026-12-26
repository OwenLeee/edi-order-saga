#!/usr/bin/env bash
# Kafka stops for 20 seconds while orders are on their way.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo send --pos 100
demo expect --wait 60 confirmed=10+ inProgress=1+
say "kafka stops"
docker stop "$(container kafka)" >/dev/null
demo expect inProgress=1+
sleep 20
say "kafka comes back"
docker start "$(container kafka)" >/dev/null
ends_well confirmed=100
