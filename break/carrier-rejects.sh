#!/usr/bin/env bash
# The carrier has no truck for every fifth order.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo carrier refuseEvery=5
demo send --pos 50
ends_well confirmed=40 cancelled=10 carrierBookings=40
