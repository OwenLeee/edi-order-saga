#!/usr/bin/env bash
# A retailer sends the same file again under another name, because our answer got lost.
. "$(dirname "$0")/lib.sh"

start_clean
say "one file with 10 orders"
demo send --pos 10 --retailer NORTHLINE
demo expect --wait 60 files=1 orders=10 contrl=1 ordrspAccepted=10
say "our CONTRL disappears, and the same file comes again under another name"
rm data/outbox/NORTHLINE/CONTRL-*.edi
drop NORTHLINE "$(ls data/archive/NORTHLINE/*.edi)" sent-again.edi
demo expect --wait 60 files=1 orders=10 contrl=1 ordrspAccepted=10 ordrspRejected=0
[ "$(ls data/archive/NORTHLINE/again | wc -l)" -eq 1 ]
demo reconcile
