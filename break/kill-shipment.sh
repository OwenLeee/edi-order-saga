#!/usr/bin/env bash
# The shipment service dies after the carrier has booked, and before it could write that down.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo carrier delayMs=1500
demo send --pos 30
hit=no
seen=0
for try in 1 2 3; do
  demo expect --wait 60 carrierBookings=$((seen + 3))+
  say "shipment is killed"
  docker kill "$(container shipment)" >/dev/null
  sleep 3
  seen="$(number carrierBookings)"
  written="$(number shipmentsBooked)"
  say "the carrier has $seen bookings, we know of $written"
  if [ "$seen" -eq $((written + 1)) ]; then
    hit=yes
    break
  fi
  say "it was not in the middle of a call (try $try)"
  docker start "$(container shipment)" >/dev/null
done
[ "$hit" = yes ]
say "shipment comes back and asks again with the same key"
demo carrier normal
docker start "$(container shipment)" >/dev/null
ends_well confirmed=30 carrierBookings=30 carrierRepeats=1+
