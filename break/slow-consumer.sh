#!/usr/bin/env bash
# The carrier is so slow that Kafka takes our consumer for dead and gives its messages to a second one, while the
# first one still works on them.
. "$(dirname "$0")/lib.sh"

impatient
export DEMO_MAX_POLL=6s
start_clean
say "two containers of shipment"
compose up --detach --wait --no-deps --no-recreate --scale shipment=2 shipment >/dev/null 2>&1
demo carrier delayMs=1000
demo send --pos 60
demo expect --wait 240 confirmed=60
docker logs "$(container shipment)" >data/shipment.log 2>&1
docker logs edi-order-saga-shipment-2 >>data/shipment.log 2>&1
# grep fails when there is none, and so does this script then.
times="$(grep -c 'consumer poll timeout has expired' data/shipment.log)"
say "Kafka gave up on a consumer $times times"
ends_well confirmed=60 carrierBookings=60
