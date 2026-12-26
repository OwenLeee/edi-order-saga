# edi-order-saga

Retailers send purchase orders as EDI files. Every order gets an answer file that says yes or no, only the broken
orders in a file are refused, and one command proves that nothing was lost and nothing was done twice. A file that
cannot be read at all is refused as a whole, with an answer that says so.

Four small Java services do the work. They share no database and talk only through Kafka. Every order needs stock and
a transport from an outside carrier that is slow, fails or says no; when that happens, the steps that were already done
are undone. The carrier is a program of this repository too, and can be told to misbehave. All companies and orders in
this repository are made up.

## Try it

You need Docker with Compose, and bash. Nothing else has to be installed.

```
./demo up                          # builds and starts everything
./demo send --pos 500 --bad 3      # three retailers send 500 orders at once, 3 of them are wrong
./demo reconcile                   # waits until all is done, then compares files, databases and answers
```

`./demo status` shows the numbers, `./demo show NORTHLINE PO-1-00040` what happened to one order, and `./demo down`
removes everything again, except the images it has built; `./demo down --images` removes those too. `./demo help` lists
the rest. Run `./demo down` before you go on with a newer version of this repository, because it has to start with empty
databases.

To send a file of your own, write it into `data/inbox/NORTHLINE` under another name, for example `orders.edi.tmp`, and
rename it to `orders.edi` when it is complete. The gateway leaves names alone that do not end with `.edi`.
A file may have up to 25 MB, and up to 200,000 messages and mistakes together. A larger one is refused as a whole.
Of the files over 5 MB only one is read at a time. Smaller ones of other retailers go on next to it, but those of the
same retailer wait behind it, because a later file may be about an order in an earlier one.

## How an order travels

```
 data/inbox/NORTHLINE/*.edi
          |
          v
   +-------------+  orders.inbound   +---------+  inventory.commands   +-----------+
   | edi-gateway | ----------------> |  order  | --------------------> | inventory |
   |             | <---------------- |         | <-------------------- |           |
   +-------------+  orders.outcomes  |         |  inventory.replies    +-----------+
          |                          |         |
          v                          |         |  shipment.commands    +-----------+  HTTP   +---------+
 data/outbox/NORTHLINE/              |         | --------------------> | shipment  | ------> | carrier |
   CONTRL-000007.edi                 |         | <-------------------- |           |         +---------+
   ORDRSP-000007-0041.edi            +---------+  shipment.replies     +-----------+
```

`CONTRL` says which messages of a file were taken in. `ORDRSP` is the answer to one order: accepted, or not and why.

- **edi-gateway** reads EDIFACT files, checks each message, and turns three retailers' habits into one format. The
  original message goes through Kafka first (`edi.messages.raw`), so it can be translated again later.
- **order** opens one order per retailer and PO number, asks for the stock, then for the transport, and decides how it
  ends. When there is no transport before the cancel date, it cancels the booking and gives the stock back.
- **inventory** sets stock aside, for the whole order or not at all.
- **shipment** books transports with the carrier and cancels them. "No answer" is not a no for it.

## Why nothing gets lost

- A service saves its change, its outgoing messages and the id of the message it handled in one database transaction.
  A separate loop sends the saved messages to Kafka.
- A file is moved out of the inbox before it is read. So the file in the archive is the one that was read, also when the
  retailer writes a new one under the same name.
- If the gateway or its database ever stops while a file is being read, that file is read alone after the restart, and
  later only after pauses that grow, so that it cannot hold up the others. It is never refused for that.
- Kafka is told "done" only after that transaction. If a service dies halfway, the message comes again, and the
  remembered id makes the repeat harmless.
- Commands say "set the reservation to 10", not "take 10 more", and carry a version.
- The carrier is asked again with the same key until the cancel date, so it books once however often we ask. After a
  cancellation its list is compared with ours every minute, in case it finished a booking later.
  When no comparison gets through for 10 minutes, the log says so as an error.
- When the carrier is away on the cancel date, the retailer hears its "no" only after the carrier is back, because we do
  not give up a booking that we could not cancel.
- When our own database is down, messages wait. When a message itself is the problem, it goes to a dead-letter topic
  after three tries, and the next one is handled.
  `./demo dead-letters` lists them, and `./demo dead-letters resend` sends them back once the reason is gone.
- An accepted order without an answer file after 10 minutes is logged as an error, wherever it is stuck.

`./demo reconcile` checks the result from the outside. It counts messages in the archived files, orders and stock in the
databases, the bookings at the carrier, and answers in the outbox folders, checks that every archived file is the one
that was read, and exits with 1 when any two do not agree.

## Break it

`./demo break all` starts from a clean stack each time, breaks something, and checks that everything still adds up:

| Name | What goes wrong |
|---|---|
| `bad-message` | some orders in a file are wrong |
| `same-file-twice` | a retailer sends the same file again under another name |
| `same-po-two-files` | an order arrives twice while the first is in progress, and once more with another quantity |
| `translator-stopped` | files are taken in, but nothing translates them |
| `kill-inventory`, `kill-order` | a service dies while orders are on their way |
| `kill-shipment` | it dies after the carrier has booked, and before it could write that down |
| `kafka-restart` | Kafka is away for 20 seconds |
| `restart-across-cancel-date` | the order service is down when the cancel date passes; what was booked in time counts |
| `slow-consumer` | Kafka takes a slow consumer for dead, and a second one gets the same messages |
| `poison-message` | one message fails each time, goes to the dead letters, and is sent back after the repair |
| `carrier-rejects` | the carrier says no to every fifth order |
| `carrier-booked-but-timeout` | it books, but its answer comes too late |
| `carrier-ignores-some` | it never answers for some orders |
| `carrier-cancel-fails` | the cancellation fails as well |
| `carrier-books-late` | it finishes a booking after the cancellation |
| `carrier-down` | it is down for a minute, in three different ways |

`./demo carrier` lists what else the carrier can do wrong, and `./demo carrier refuseEvery=5` makes it do that.
It keeps all its bookings in memory, and ends somewhat above 100,000 of them.

## What works, and what comes later

This is stage 2 of 4.

1. **One file works:** orders in, answers out, stock reserved.
2. **Undoing finished steps** (this stage): a carrier that is slow, fails or says no, and a Saga that puts the
   stock back.
3. **Many orders at once:** how fast it is, and what limits it.
4. **Change orders and replay:** correcting orders after a mistake in the translation.

It is made for one laptop: one Kafka broker, no TLS, no login, no passwords. The ports are open to your own machine
only. Do not run it like this anywhere else.

## Tests

```
export JAVA_HOME=...      # a JDK 25
export DOCKER_HOST="$(docker context inspect -f '{{.Endpoints.docker.Host}}')"
./mvnw verify
```

The tests use a real PostgreSQL and a real Kafka in containers, not imitations. The second line is only needed when your
Docker does not listen on `/var/run/docker.sock`.

## Who wrote what

AI agents wrote the code, the tests and the documents. Owen Lee decided what to build and how the parts work together.
The decisions that shaped the project are in [docs/adr](docs/adr).

## License

[MIT](LICENSE)
