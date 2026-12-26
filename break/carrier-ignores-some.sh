#!/usr/bin/env bash
# The carrier never answers for every fifth order. We go on asking until the cancel date, then undo.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
demo carrier ignoreEvery=5
demo send --pos 20 --retailer NORTHLINE --cancel-in 60
demo expect --wait 50 confirmed=16 booking=4
ends_well confirmed=16 cancelled=4 carrierBookings=16
