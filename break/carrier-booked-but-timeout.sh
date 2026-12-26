#!/usr/bin/env bash
# The carrier books, but for every fifth order its answer comes after we have hung up.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo carrier answerLateEvery=5
demo send --pos 20
ends_well confirmed=20 carrierBookings=20 carrierRepeats=4+
