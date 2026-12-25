#!/usr/bin/env bash
# Some orders in the files are wrong. Only those are refused.
. "$(dirname "$0")/lib.sh"

start_clean
say "30 orders, 3 of them wrong"
demo send --pos 30 --bad 3
demo expect --wait 60 messages=30 refused=3 orders=27
demo reconcile
