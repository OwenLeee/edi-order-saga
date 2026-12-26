#!/usr/bin/env bash
# The inventory service dies while orders are on their way, and comes back half a minute later. It is much faster than
# the carrier and may have reserved everything by then, so the second half of the orders comes while it is dead.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo send --pos 50 --seed 1
demo expect --wait 60 confirmed=10+
say "inventory is killed"
docker kill "$(container inventory)" >/dev/null
demo send --pos 50 --seed 2
sleep 30
demo expect --wait 60 reserving=50+
say "inventory comes back"
docker start "$(container inventory)" >/dev/null
ends_well confirmed=100
