# Limits

What is not built yet, what the Saga relies on, and what the checks do not prove.

## Not built yet

This is stage 2 of 4: orders come in, get stock and a transport, and are undone when one of them cannot be had.

- **Volume (stage 3).** Each service reads each topic with one consumer, although the 6 partitions leave room for 6. How
  fast it is, and what limits it, has not been measured yet.
- **Change orders and replay (stage 4).** The original messages stay in Kafka for 7 days so that they can be translated
  again after a mistake, but there is no command for it yet. An order that was sent cannot be changed: our answer to a
  second version of it says to send a change order, but those are refused as well. And a PO number that got a no never
  gets a yes, so the retailer needs a new number.

## What the gateway does not look at

- It reads the PO number, the cancel date, and the articles and quantities. Anything else, such as a price, a delivery
  address or a delivery date, is ignored without a word, and the order can still get a yes.
- A file with a control reference that was used before is not noticed. Only the same bytes count as the same file.

## What the Saga relies on

- **The carrier's clock.** Whether a booking was made in time is decided by the time that the carrier wrote on it.
- **An answer before the cancel date.** When the carrier books in time, but none of its answers gets through before the
  cancel date, the booking is cancelled. The retailer gets a no although there was a truck.
- **A clear no.** Only the answer 422 is a no. Every other error counts as no answer, also one that never goes away, and
  the carrier is asked again until the cancel date.
- **A key and a list.** The same key must lead to one booking however often we ask. Without a list of its bookings, one
  that the carrier finishes after our cancellation would never be found.
- **A carrier that cancels in the end.** A cancellation that fails is repeated for as long as it takes. If the carrier
  refuses it for good, the order stays open.
- A booking that the carrier loses by itself is noticed only by `./demo reconcile`.

## When something is away for long

- When the carrier is away for hours, nothing is lost, but every open order waits, and so does its retailer. Its stock
  stays set aside meanwhile, so another order can be turned down for lack of it. When the cancel date passes, the "no"
  still has to wait for the carrier: a booking that could not be cancelled is not given up.
- There is no common pause. Each open order asks again on its own, and a carrier that takes every request and never
  answers costs 2 seconds each time. Measured with 530 open orders and one hour of that: 2,381 commands were waiting at
  the end, and 46 seconds after the carrier was back everything had ended. 39 of these orders had their cancel date in
  the middle of the hour and got their "no" half an hour late. Calculated for 1,000 open orders and 6 hours: 27,000
  commands, worked off in 3 minutes.
- When `shipment` itself is away for a day, 1,000 open orders make 145,000 commands, worked off in 13 minutes
  (calculated as well).
- When the carrier's list of bookings cannot be read for 10 minutes, `shipment` writes that into its log, and again
  every minute. Until the list can be read, a booking that the carrier made after our cancellation stays there.
- Kafka keeps messages for 7 days. When `order` or the gateway is away for longer, the orders and answers that waited
  for it can be gone. The gateway goes on reporting them as overdue, but nothing sends them again. For `inventory` and
  `shipment` that is different, because `order` asks them again every 10 minutes.

## What the checks do not prove

- `./demo reconcile` compares what went in with what came out. A mistake in the translation that is wrong on both sides,
  such as a misread quantity, would not show there. The tests of `edi` and `edi-gateway` are for that.
- It does not ask whether a no was right: an order that was turned down by mistake adds up as well. And it reads the
  pieces of each booking from a list that only the simulated carrier has.
- The scripts of `./demo break` let one thing go wrong at a time, for a minute or two. Two at a time and an hour without
  the carrier were tried separately, without a script.
- 14 of these 17 scripts run with shorter times than the system has otherwise. In 13 of them the carrier is asked again
  after 3 to 10 seconds instead of 30 seconds to 5 minutes, and its list is compared every 5 seconds instead of every
  minute. The error about a list that cannot be read for 10 minutes was tried with 20 and 30 seconds.
- There is one Kafka broker and one PostgreSQL server. Losing a disk is not covered.
- The three retailers are made up. Their files use a small part of EDIFACT: ORDERS and ORDRSP of D.01B, and CONTRL in
  version D.3, with the segments that these examples need. No real retailer has tested them, and no real carrier.
- It was tested on macOS and on Ubuntu 26.04, both on an ARM processor: all tests, "Run it locally" and all 17 scripts.
  On an x86-64 processor GitHub runs the tests and "Run it locally" after every change, but not the 17 scripts. Windows
  has not been tried.

## What it refuses because of its size

- A file may have up to 25 MB, and up to 200,000 messages and mistakes together. A larger one is refused as a whole.
- The UNB line of a file may have up to 1,000 characters. The standard allows a little over 200.
- An order may have up to 500 KB of text, and its reference up to 35 characters (the standard allows 14). Any other is
  refused, and the rest of the file goes on.

For something that is too large the receipt has only the general error code 18, without the reason. Of one order it
names at most 1,000 mistakes.

## When a file stops the gateway

No file is known that does. If one ever stops the gateway or its database, it is read alone after that, and later only
after pauses that grow to an hour, so that the others go on. What this costs:

- A file that waits can be read after a later one about the same order.
- We cannot know why the gateway stopped. A restart by hand in the middle of a file counts too.
- It does not help when the gateway has only just enough memory: then it becomes very slow instead of stopping. That was
  seen with a sixth of the memory that it has here, never with all of it.

## Made for one laptop

- No passwords, no login and no encryption. The ports are open to your own machine only.
- No metrics and no alerts. What goes wrong is in the logs and in `./demo status`, and somebody has to look there.
- Sent messages, handled ids and dead letters are never deleted, so they keep growing.
- The simulated carrier keeps all its bookings in memory. With the 192 MB that it has here it stops at about 127,000,
  and only `./demo down` helps then.
- A newer version of this repository does not take over the databases of an older one. Run `./demo down` in between.
