#!/usr/bin/env bash
# The whole carrier is down for a minute, in three different ways. Every order waits, and none is cancelled.
. "$(dirname "$0")/lib.sh"

impatient
start_clean
say "it answers 503 to everything"
demo carrier failAll=true
demo send --pos 20 --seed 1
sleep 60
demo expect --wait 10 booking=20 cancelled=0
demo carrier normal
demo expect --wait 120 confirmed=20 cancelled=0

say "it cannot be reached"
docker stop "$(container carrier-sim)" >/dev/null
demo send --pos 20 --seed 2
sleep 60
demo expect --wait 10 booking=20 cancelled=0
docker start "$(container carrier-sim)" >/dev/null
demo expect --wait 120 confirmed=40 cancelled=0

say "it takes every request and never answers"
demo carrier ignoreEvery=1
demo send --pos 20 --seed 3
sleep 60
demo expect --wait 10 booking=20 cancelled=0
demo carrier normal
ends_well confirmed=60 cancelled=0 carrierBookings=60
