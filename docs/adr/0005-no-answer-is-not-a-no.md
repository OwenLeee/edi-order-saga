# 5. No answer is not a no

**Question.** We ask the carrier for a transport over HTTP, and no answer comes within 2 seconds. Was it booked or not?

**Decision.** We do not know, and we act like that. "No answer" is a result of its own, next to "booked" and "refused".

- We ask again with the same `Idempotency-Key`, so that the carrier books once however often we ask. The pauses grow,
  and only the order's cancel date ends the asking. There is no largest number of tries.
- After the cancel date we always cancel, even when we have never heard of a booking.
- If `shipment` already knows of a booking that was made in time, the order is confirmed after all. What counts is the
  time that the carrier wrote on the booking, not when `order` hears of it. A booking whose answer never reached us is
  cancelled, even if it was made in time.
- Once a minute the carrier's list of bookings is compared with our records, and every booking that belongs to a
  cancelled order is cancelled again. A carrier may still finish a booking after it told us that there is none.
  When no comparison gets through for 10 minutes, that is an error in the log.

**Why.** Both guesses are expensive. Taking silence for a no sends a truck to an order that we refused. Taking it for a
yes promises a truck that nobody has booked.

**What else was possible**

- *Give up after three tries.* Then a carrier that is down for ten minutes costs us every order of those ten minutes,
  although most of them have days left.
- *Stop asking for all orders while the carrier seems to be down.* That saves many useless calls. But from outside,
  one order that the carrier cannot handle looks the same as a carrier in trouble. We do not guess which of the two it
  is, and each order waits on its own.

**What it costs**

- An order can stay open until its cancel date, and the retailer waits as long for an answer.
- When the carrier is away on the cancel date, the retailer hears its "no" only after the carrier is back, because we do
  not give up a booking that we could not cancel.
- With a carrier that takes every request and never answers, each command costs 2 seconds. A long outage with many open
  orders makes a long queue in Kafka, which is worked off after the carrier is back.
- It needs a carrier that knows such a key, has a list of its bookings, and has a clock that we can trust.
