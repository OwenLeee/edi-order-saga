#!/usr/bin/env bash
# The inventory service dies while orders are on their way, and comes back half a minute later.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo send --pos 100
demo expect --wait 60 confirmed=10+
say "inventory is killed"
docker kill "$(container inventory)" >/dev/null
demo expect inProgress=1+
sleep 30
demo expect inProgress=1+
say "inventory comes back"
docker start "$(container inventory)" >/dev/null
ends_well confirmed=100
