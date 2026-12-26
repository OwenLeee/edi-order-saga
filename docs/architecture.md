# Architecture

Four Spring Boot services in Java 25, each with its own PostgreSQL database. They never call each other: everything
between them goes through Kafka. Only `shipment` talks to somebody outside, the carrier, over HTTP.

| Service | Its database holds | What it does |
|---|---|---|
| `edi-gateway` | files, messages, answers | reads and checks EDIFACT files, turns three retailers' habits into one format, writes receipts and answers |
| `order` | orders, their timeline | opens one order per retailer and PO number, asks for one step after the other, and undoes the finished ones when a later one fails |
| `inventory` | stock, reservations | sets stock aside, for the whole order or not at all |
| `shipment` | one booking per order | books transports with the carrier and cancels them |

`carrier-sim` plays the carrier: a small HTTP server with a list of bookings, which can be told to misbehave. The
services know nothing about it except its address.

## The path of an order

1. A file appears in `data/inbox/<retailer>/`. The gateway leaves it alone until it has not changed for a second,
   because it may still be on its way. Then it moves the file to a folder of its own and reads it there. So the file in
   the archive is the one that was read, even when the retailer writes a new one under the same name in the meantime.
   The files of one retailer are read one after the other, oldest first. The retailers do not wait for each other,
   except that only one file over 5 MB is read at a time.
2. The gateway checks every order in the file. In one database transaction it saves the file, its messages, what goes to
   Kafka and the receipt (CONTRL), which says for each order whether it was taken in. The same bytes from the same
   retailer count as one file, however often they arrive.
3. The original text of each accepted order goes to `edi.messages.raw`, where Kafka keeps it for 7 days. The gateway
   reads it back from there, translates it and sends it to `orders.inbound`.
4. `order` opens one order per retailer and PO number and sends inventory a command: set the reservation of this order
   to these pieces. An order that arrives after its cancel date is turned down at once. When the same PO comes again
   with the same content, it gets the same answer as the first. With other content it is turned down.
5. `inventory` locks the stock of every article in the order, always in the same sequence so that two orders cannot
   block each other, and says yes only when all of it is there.
6. `order` then asks `shipment` for a transport. `shipment` calls the carrier, outside any database transaction, and
   reports one of three things: booked, refused, or no answer.
7. `order` decides how it ends, as the next section says, and sends the outcome to the gateway.
8. The gateway saves the answer (ORDRSP) and then writes the file to `data/outbox/<retailer>/`. The answer counts as
   given only when its file is really there.

## The Saga: when a later step cannot be done

There is no transaction across two services and a carrier. So `order` remembers in one row where each order stands, and
goes back step by step when it cannot go on.

<p align="center"><img src="saga.png" width="100%" alt="The seven states of an order and the ways between them. Forward: RESERVING, BOOKING, CONFIRMED. Without enough stock: from RESERVING to REJECTED. Back, in violet: from BOOKING to CANCELLING when the cancel date passes or the booking came too late, from there to RELEASING, and from RELEASING to CANCELLED. A refused booking goes straight from BOOKING to RELEASING. Stock that was set aside only after the cancel date goes from RESERVING to RELEASING. From CANCELLING there is one way forward again, to CONFIRMED, when it had been booked in time after all."></p>

The whole rule is one table in [`Saga.java`](../order/src/main/java/dev/owenlee/edisaga/order/Saga.java):

| State | It waits for | What can come next |
|---|---|---|
| `RESERVING` | the stock | set aside: `BOOKING`. Not enough, or an article that we do not have: `REJECTED`, there is nothing to undo. Set aside only after the cancel date: `RELEASING` |
| `BOOKING` | the transport | booked in time: `CONFIRMED`. Refused: `RELEASING`. Booked too late, or the cancel date passes without an answer: `CANCELLING` |
| `CANCELLING` | the cancelled transport | cancelled: `RELEASING`. `shipment` already knew of a booking that was made in time: `CONFIRMED` |
| `RELEASING` | the stock given back | `CANCELLED`, and the retailer gets a no with the reason |

- **No answer is not a no.** The carrier may have booked, so it is asked again with the same key: after 30 seconds, then
  1, 2, 4 and at most 5 minutes, until the order's cancel date. However often it is asked, it books once.
- **The time on the booking counts,** not the time when `order` hears of it. An answer can wait in Kafka while `order`
  is down. But a booking whose answer never reached `shipment` is cancelled, even if it was made in time.
- **Undoing is never given up.** A cancellation that fails is repeated for as long as it takes.
- **Once a minute `shipment` compares the carrier's list with its own records** and cancels again whatever belongs to an
  order that was refused or cancelled. A carrier can finish a booking after it said that there was none. When no
  comparison gets through for 10 minutes, the log says so.
- When not even our own service replies for 10 minutes, the command is sent again and the order is marked "needs
  attention". That never cancels anything.

[Decision 4](adr/0004-one-service-leads-the-saga.md) explains why one service leads,
[decision 5](adr/0005-no-answer-is-not-a-no.md) what "no answer" costs.

## Topics

| Topic | From | To | What |
|---|---|---|---|
| `edi.messages.raw` | edi-gateway | edi-gateway | the original text of one order |
| `orders.inbound` | edi-gateway | order | the same order in the common format |
| `inventory.commands` | order | inventory | set the reservation of this order to these pieces, or to nothing |
| `inventory.replies` | inventory | order | set aside, refused and why, or given back |
| `shipment.commands` | order | shipment | book a transport, or cancel it unless `shipment` knows that it was booked in time |
| `shipment.replies` | shipment | order | booked, refused and why, cancelled, or no answer |
| `orders.outcomes` | order | edi-gateway | how the order ended |

Every topic has 6 partitions. The key of every message is the retailer and the PO number, so messages about one order
stay in order. Each consumer group has its own dead-letter topic, `<topic>.<group>.dlt`.

## The four rules that keep it right

1. **One transaction.** A service saves its change, the messages to send (table `outbox`) and the id of the message it
   just handled (table `processed_message`) together. A separate loop sends the outbox to Kafka.
2. **Kafka hears "done" last,** after that transaction.
3. **A known id is skipped.** So a message that comes twice does its work once.
4. **Commands say what the result must be** and carry a version. A smaller version is ignored, the same version gets the
   same answer again.

A call to the carrier cannot be part of a transaction. So `shipment` writes down what it is about to do, calls, and then
saves the answer together with the id. If it dies in between, the message comes again and the carrier is asked again,
with the same key.

[Decision 2](adr/0002-outbox-instead-of-kafka-transactions.md) explains why, and what it costs.

## When something fails

| What fails | What happens |
|---|---|
| The carrier says no | The stock goes back and the retailer gets the carrier's reason. |
| The carrier gives no answer | It is asked again until the order's cancel date. Then the transport is cancelled in any case, and the stock goes back. |
| The carrier books after we cancelled | The comparison with its list finds the booking and cancels it again. |
| A service stops halfway | Nothing was saved, or everything was, and the message comes again. If it was already handled, its id is known. Only `shipment` saves twice: before it calls the carrier, and after. |
| A service is down | Its messages wait in Kafka until it is back, for up to 7 days. |
| Our own database cannot be reached | The message waits in place for as long as it takes. Nothing is thrown away. |
| A file is damaged or too large, or names the wrong sender | It is refused as a whole and the receipt says so. The next file is read. |
| The gateway or its database stops while a file is read | Nothing of the file is saved. It is read again alone, and the other retailers wait meanwhile, for at most 10 minutes. After a second stop it is read only after a pause of 1 minute, then 2, 4 and up to 60, and the files behind it go first. It is never refused for that. |
| A message itself is the problem | Three tries, then it goes to the dead letters and the next one is handled. `./demo dead-letters resend` sends it back after the repair. |
| Nothing fails, but an order stops moving | After 10 minutes without an answer file it is logged as an error, wherever it is stuck. |

## What reconcile compares

`./demo reconcile` waits until no order is in progress any more, for at most 300 seconds, and then looks at the files,
three databases and the carrier's list itself:

- the orders in the archived files = accepted + refused; a file that was refused as a whole does not count
- each archived file is the one that was read (SHA-256)
- accepted orders = orders opened + messages for a PO that already had one
- every order has ended
- for each article: starting quantity = available + pieces of confirmed orders
- for each order: `inventory` holds exactly the pieces of a confirmed order, and nothing for any other
- the carrier has exactly one booking for each confirmed order, with the same pieces, and no other booking
- each file has one receipt, and each accepted order has one answer that says the right thing
- there are no dead letters

What `shipment` has written down about its bookings is not used. It could be wrong in the same way as the orders.
