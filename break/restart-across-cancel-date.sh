#!/usr/bin/env bash
# The order service is down when the cancel date passes. The carrier booked 16 of 20 orders in time, and its answers
# wait in Kafka. Those 16 count, although we hear of them too late.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
docker stop "$(container shipment)" >/dev/null
demo carrier ignoreEvery=5
sent="$(demo send --pos 20 --retailer NORTHLINE --cancel-in 120)"
echo "$sent"
cancel_date="${sent##* }"
demo expect --wait 60 booking=20
say "order stops, and only now shipment asks the carrier"
docker stop "$(container order)" >/dev/null
docker start "$(container shipment)" >/dev/null
demo expect --wait 60 carrierBookings=16
say "waiting until $cancel_date is over"
while ! [[ "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$cancel_date" ]]; do
  sleep 1
done
demo expect booking=20
say "order comes back"
docker start "$(container order)" >/dev/null
ends_well confirmed=16 cancelled=4 carrierBookings=16
