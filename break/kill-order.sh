#!/usr/bin/env bash
# The order service dies while orders are on their way, and comes back half a minute later.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo send --pos 100
demo expect --wait 60 confirmed=10+
say "order is killed"
docker kill "$(container order)" >/dev/null
demo expect inProgress=1+
sleep 30
demo expect inProgress=1+
say "order comes back"
docker start "$(container order)" >/dev/null
ends_well confirmed=100
