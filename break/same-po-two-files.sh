#!/usr/bin/env bash
# The same order arrives twice while the first one is still in progress, and once more with another quantity.
. "$(dirname "$0")/lib.sh"

start_clean
say "inventory stops, so the first order cannot end yet"
docker stop edi-order-saga-inventory-1 >/dev/null
drop NORTHLINE break/files/po-first.edi po-first.edi
demo expect --wait 60 orders=1 inProgress=1
say "the same order in another file, and the same PO number with another quantity"
drop NORTHLINE break/files/po-again.edi po-again.edi
drop NORTHLINE break/files/po-other-quantity.edi po-other-quantity.edi
demo expect --wait 60 accepted=3 orders=1 inProgress=1 ordrspAccepted=0 ordrspRejected=1
say "inventory comes back"
docker start edi-order-saga-inventory-1 >/dev/null
demo expect --wait 90 orders=1 confirmed=1 ordrspAccepted=2 ordrspRejected=1
demo reconcile
