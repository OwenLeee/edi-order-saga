#!/usr/bin/env bash
# The carrier finishes a booking after it told us, on our cancellation, that there is none. Nobody answers for it any
# more, so only the comparison with the carrier's list finds it.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo carrier bookLateEvery=5
demo send --pos 20 --retailer NORTHLINE --cancel-in 60
ends_well confirmed=16 cancelled=4 carrierLate=4 carrierBookings=16
