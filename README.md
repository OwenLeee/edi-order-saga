# edi-order-saga

Retailers send purchase orders as EDI files. Every order gets an answer file that says yes or no, only the broken
orders in a file are refused, and one command proves that nothing was lost and nothing was done twice. A file that
cannot be read at all is refused as a whole, with an answer that says so.

Three small Java services do the work. They share no database and talk only through Kafka. All companies and orders in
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
the rest.

To send a file of your own, write it into `data/inbox/NORTHLINE` under another name, for example `orders.edi.tmp`, and
rename it to `orders.edi` when it is complete. The gateway leaves names alone that do not end with `.edi`.
A file may have up to 25 MB, and up to 200,000 messages and mistakes together. A larger one is refused as a whole.
Of the files over 5 MB only one is read at a time; smaller ones go on next to it.

## How an order travels

```
 data/inbox/NORTHLINE/*.edi
          |
          v
   +-------------+  orders.inbound   +---------+  inventory.commands   +-----------+
   | edi-gateway | ----------------> |  order  | --------------------> | inventory |
   |             | <---------------- |         | <-------------------- |           |
   +-------------+  orders.outcomes  +---------+  inventory.replies    +-----------+
          |                               |                                  |
          v                            orders,                             stock,
 data/outbox/NORTHLINE/               timeline                          reservations
   CONTRL-000007.edi        which messages of the file were taken in
   ORDRSP-000007-0041.edi   the answer to one order: accepted, or not and why
```

- **edi-gateway** reads EDIFACT files, checks each message, and turns three retailers' habits into one format. The
  original message goes through Kafka first (`edi.messages.raw`), so it can be translated again later.
- **order** opens one order per retailer and PO number and decides how it ends.
- **inventory** sets stock aside, for the whole order or not at all.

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
- When our own database is down, messages wait. When a message itself is the problem, it goes to a dead-letter topic
  after three tries, and the next one is handled.
- An accepted order without an answer file after 10 minutes is logged as an error, wherever it is stuck.

`./demo reconcile` checks the result from the outside. It counts messages in the archived files, orders and stock in the
three databases, and answers in the outbox folders, checks that every archived file is the one that was read, and exits
with 1 when any two do not agree.

## Break it

`./demo break all` starts from a clean stack each time, breaks something, and checks that everything still adds up:

| Name | What goes wrong |
|---|---|
| `bad-message` | some orders in a file are wrong |
| `same-file-twice` | a retailer sends the same file again under another name |
| `same-po-two-files` | an order arrives twice while the first is in progress, and once more with another quantity |
| `translator-stopped` | files are taken in, but nothing translates them |

## What works, and what comes later

This is stage 1 of 4.

1. **One file works** (this stage): orders in, answers out, stock reserved.
2. **Undoing finished steps:** a carrier that is slow, fails or says no, and a Saga that puts the stock back.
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
