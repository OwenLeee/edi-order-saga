#!/usr/bin/env bash
# Files are taken in, but nothing translates them. No error anywhere: only the watch for missing answers notices.
. "$(dirname "$0")/lib.sh"

export DEMO_OVERDUE_AFTER=5s
start_clean
demo translator stop
say "20 orders arrive while the translator is stopped"
demo send --pos 20
demo expect --wait 60 accepted=20 orders=0 overdue=20
demo translator start
demo expect --wait 60 overdue=0 orders=20
demo reconcile
