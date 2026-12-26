#!/usr/bin/env bash
# The carrier never answers for every fifth order, and then even the cancellation fails twice.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo carrier ignoreEvery=5 failCancels=2
demo send --pos 20 --retailer NORTHLINE --cancel-in 60
ends_well confirmed=16 cancelled=4 carrierBookings=16 carrierFailedCancels=8
