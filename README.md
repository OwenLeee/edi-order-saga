<p align="center"><img src="docs/readme/banner.png" width="100%" alt="edi-order-saga, an event-driven backend in Java and Kafka. Hundreds of orders arrive at once. Every one gets an answer, and what cannot be finished is undone. Beside it 500 squares, one for each order of a real run: 474 confirmed, 14 undone, 9 turned down, 3 refused."></p>

<p align="center">
  <a href="docs/architecture.md">Architecture</a> · <a href="docs/adr/">Decision records</a> · <a href="docs/limits.md">Limits</a> · <a href="#run-it-locally">Run it locally</a>
</p>
<p align="center"><a href="https://github.com/OwenLeee/edi-order-saga/actions/workflows/ci.yml"><img src="https://github.com/OwenLeee/edi-order-saga/actions/workflows/ci.yml/badge.svg" alt="CI status"></a></p>

# edi-order-saga

Retailers send their purchase orders as EDI files, hundreds of orders at a time. edi-order-saga checks every order, sets the stock aside, books a transport with a carrier and writes back an answer: yes, or no and why. When the carrier says no, or says nothing at all, the steps that were already done are undone. Four small services do this. They share no database and talk only through messages, and one command proves afterwards that the orders, the stock and the carrier's own list agree.

This is stage 2 of 4, and [what is missing](docs/limits.md) is written down. All companies and orders here are made up. The carrier is a small program in this repository that can be told to misbehave.

<p align="center"><img src="docs/readme/overview.gif" width="100%" alt="A loop of 15 seconds. The carrier is told to have no truck for every 34th order, then one command sends 500 orders. 500 empty squares fill up as the answers are written, 5 times as fast as in the real run: 474 confirmed, 14 undone because there is no truck, 9 turned down because there is not enough stock, 3 refused because the order is broken. Then ./demo reconcile prints seven checks, all ok, and the line Everything adds up."></p>

## The problem

<p align="center"><img src="docs/readme/problem.png" width="100%" alt="Three cards. Half an order is done, and the rest fails: the stock is set aside, and then there is no truck, so somebody has to give the stock back, or it stays blocked for an order that will never leave. A lost order makes no noise: when a message gets stuck between two systems, there is no error to see, and the retailer finds out when the goods do not come. The same order comes twice: a retailer who hears nothing sends the file again, and handled twice, it takes the stock twice."></p>

## How it works

### 1. Three retailers send 500 orders at once

Each retailer drops its files into its own folder, and each writes an order in its own way. NORTHLINE orders in pieces, BAYSIDE in cartons, and ORCHARD uses other separators and puts its own article number first. The gateway turns all three into one format, so the other services never see the difference.

<p align="center"><img src="docs/readme/step-1-dialects.png" width="100%" alt="The first order of each retailer, as sent and as the other services see it. NORTHLINE sends 14 pieces, which becomes 14 × HA-1012. BAYSIDE sends 2 cartons of 12, which becomes 24 × HA-1009. ORCHARD sends its own number 400002 and a cancel date without a time, which becomes 1 × HA-1002 with the same cancel date as the others."></p>

### 2. Only the broken orders are refused

Every order in a file is checked on its own. Here 3 of the 500 are wrong: one has no cancel date, one counts its lines wrong and one uses a unit nobody knows. The retailer gets a receipt that names the broken order and the kind of mistake, and the other 497 go on. A whole file is refused only when something is wrong with the file itself, for example when its end is missing, its count is wrong or it names the wrong sender. Then the receipt says so.

<p align="center"><img src="docs/readme/step-2-refused.png" width="100%" alt="Three files of 50 orders with one broken order each. PO-1-00084 from ORCHARD: the message has no cancel date (DTM+61). PO-1-00251 from BAYSIDE: CNT counts 91 lines, the order has 1. PO-1-00417 from ORCHARD: unknown unit 'XXX', ORCHARD orders in PCE. Under them, four lines of the receipt CONTRL-000001.edi: order 28 is refused, something is missing at its third segment."></p>

### 3. Stock is set aside for the whole order, or not at all

One article, HA-1020, is short on purpose: 200 pieces, and 12 orders want 60 each. The first three to arrive get them. The others are turned down, and nothing stays set aside for them, not even the articles that were in stock.

<p align="center"><img src="docs/readme/step-3-stock.png" width="100%" alt="The 200 pieces of HA-1020 as a bar: 60 each for PO-1-00080, PO-1-00040 and PO-1-00120, 20 left. Under it two orders. PO-1-00040 is confirmed, and each of its 5 articles is set aside. PO-1-00440 is turned down, not enough stock for HA-1020, and nothing is set aside for it, although its other 4 articles were there."></p>

### 4. When there is no truck, the stock goes back

Next, the carrier is asked for a transport. In this run it has no truck for every 34th order. By then the stock is already set aside, so the order goes back the way it came: the stock is released, and the retailer gets a no with the carrier's reason. `./demo show` tells what happened to an order, and when.

<p align="center"><img src="docs/readme/step-4-undone.png" width="100%" alt="The output of ./demo show NORTHLINE PO-1-00034, 10 lines with the time of each. The stock is reserved at 18:06:45.771, the carrier refuses at 18:06:49.690 because there is no truck on that day, and the stock is released at 18:06:49.747. Under it what is left: 0 pieces set aside of the 4 articles, and no booking. The answer to NORTHLINE has code 27, not accepted, and the reason."></p>

### 5. One command proves that it all adds up

`./demo reconcile` asks none of the services. It counts the orders in the files that came in, the orders and the stock in the databases, the bookings on the carrier's own list and the answers in the folders, and compares them. If any two do not agree, it says which and ends with exit code 1.

<p align="center"><img src="docs/readme/step-5-reconcile.png" width="100%" alt="The output of ./demo reconcile, seven checks, all ok: 500 messages are 497 accepted and 3 refused, 497 orders were opened, 0 have not ended, the stock of 20 of 20 articles adds up and 0 ended orders have the wrong pieces set aside, 474 confirmed orders have 474 bookings at the carrier, 12 files have 12 receipts and 497 messages have 497 answers with the right content, 0 dead letters. Everything adds up."></p>

### 6. Then 17 things go wrong on purpose

`./demo break all` starts from a clean system each time, breaks one thing and runs the same proof again. Services are killed in the middle of their work, Kafka goes away, and the carrier says no, answers too late, never answers, or books after it was told not to.

<p align="center"><img src="docs/readme/step-6-break.png" width="100%" alt="All 17 pass. What arrives is wrong: some orders in a file are broken; the same file comes again under another name; the same order comes again, once with another quantity; files are taken in, and nobody translates them. Something of ours stops: inventory is killed; order is killed; shipment is killed right after the carrier has booked; Kafka is away for 20 seconds; order is down when the cancel date passes; two shipment services get the same messages; one message makes inventory fail each time. The carrier misbehaves: it has no truck; it books, and answers too late; it never answers; it never answers, and then it fails to cancel; it books after it was told to cancel; it is down for a minute."></p>

## What is inside

<table>
  <tr>
    <td width="50%" valign="top"><img src="docs/readme/inside-no-answer.png" width="100%" alt="One order that gets neither a yes nor a no, with the times of a real run. 18:07:30, asked for a transport: no answer. 18:08:02, asked again, same key: not yet (409). 18:09:02, asked again, same key: not yet (409). 18:10:00, the cancel date: cancelled. 18:10:05, the carrier books it after all. 18:10:39, found on its list: cancelled again."><br><b>No answer is not a no</b><br>When the carrier gives no clear answer, it may or may not have booked. So it is asked again with the same key until the order's cancel date, and then the transport is cancelled in any case. If the carrier books after that, a comparison with its list finds it. <a href="docs/adr/0005-no-answer-is-not-a-no.md">Decision 5</a></td>
    <td width="50%" valign="top"><img src="docs/readme/inside-saga.png" width="100%" alt="The seven states of an order. Forward: RESERVING, BOOKING, CONFIRMED. Back: CANCELLING, RELEASING, CANCELLED. Without enough stock: REJECTED, with nothing to undo."><br><b>The whole Saga is one table</b><br>One service leads, and one small table says what comes next in which state. A test checks every pair of state and event. <a href="order/src/main/java/dev/owenlee/edisaga/order/Saga.java">Saga.java</a>, <a href="docs/adr/0004-one-service-leads-the-saga.md">decision 4</a></td>
  </tr>
  <tr>
    <td width="50%" valign="top"><img src="docs/readme/inside-outbox.png" width="100%" alt="Three things saved together in one database transaction: what changed, what to tell the others, and which message this was"><br><b>Nothing is half saved</b><br>A service saves its change, its outgoing messages and the id of the message it handled in one transaction. If it dies before that, the message comes again; if it dies after, the repeat is recognised. <a href="docs/adr/0002-outbox-instead-of-kafka-transactions.md">Decision 2</a></td>
    <td width="50%" valign="top"><img src="docs/readme/inside-versions.png" width="100%" alt="What inventory hears about one order. Command 1: set it to 10, so 10 are set aside. Command 1 comes again: same answer, still 10. Command 3: set it to nothing, so it is undone. Command 1 comes late: ignored, still 0. Command 2 was for the transport."><br><b>Commands that can be repeated</b><br>A command says "set the reservation to 10", never "take 10 more", and carries a number. Undoing is one more command, "set it to nothing". Sent twice or arriving late, a command does no harm. <a href="inventory/src/main/java/dev/owenlee/edisaga/inventory/ReservationHandler.java">ReservationHandler.java</a></td>
  </tr>
</table>

## Architecture

Four Spring Boot services, each with its own PostgreSQL database, and Kafka between them. The carrier is somebody else's system and is reached over HTTP. The numbers are where steps 1 to 4 above happen; steps 5 and 6 look at everything from the outside.

<p align="center"><img src="docs/readme/architecture.png" width="100%" alt="Four services as columns, with the data folder on the left and the carrier on the right, and what travels between them from top to bottom. 1: the retailers' orders (ORDERS) go from the data folder to edi-gateway. 2: edi-gateway writes the receipt (CONTRL). Then everything goes through Kafka, 7 topics: edi.messages.raw from edi-gateway to itself, orders.inbound to order, 3: inventory.commands from order to inventory and inventory.replies back, 4: shipment.commands from order to shipment, which books, cancels and lists at the carrier over HTTP, shipment.replies back, and orders.outcomes to edi-gateway. At the end edi-gateway writes the answer (ORDRSP)."></p>

More detail is in [docs/architecture.md](docs/architecture.md), and the reasons are in the [decision records](docs/adr/).

## Repository layout

```
edi-order-saga/
├── edi-gateway/     reads the order files, writes receipts and answers
├── order/           one order per retailer and PO number, leads the Saga
├── inventory/       the stock, and what is set aside for which order
├── shipment/        books transports with the carrier, and cancels them
├── carrier-sim/     plays the carrier, and misbehaves when it is told to
├── edi/             reads and writes EDIFACT, and knows how each retailer writes
├── contracts/       the messages that the services send each other
├── messaging/       outbox, handled ids and error handling, shared by the services
├── demo-tools/      makes orders, shows numbers, compares everything
├── break/           the scripts that let things go wrong
├── demo             the one command for all of it
└── docs/            architecture, decision records, limits, development
```

## Run it locally

Needs Docker with Compose, and bash. Java does not have to be installed.

```sh
git clone https://github.com/OwenLeee/edi-order-saga.git
cd edi-order-saga

./demo up                        # builds and starts everything
./demo carrier refuseEvery=34    # the carrier has no truck for every 34th order
./demo send --pos 500 --bad 3    # 500 orders from three retailers, 3 of them wrong
./demo reconcile                 # waits until all is done, then compares everything
./demo down                      # removes the containers and the data again
```

The first `./demo up` downloads the images and builds the services, which takes a few minutes. The seven containers use about 2.0 GB of memory. `./demo help` lists the other commands, and [Development](docs/development.md) says what else the carrier can do wrong.

It is made for one laptop: no passwords, no encryption, and ports that are open to your own machine only. Do not run it like this anywhere else.

## Docs

- [Architecture](docs/architecture.md): the path of an order step by step, the states of the Saga, the topics, and what happens when something fails.
- Decision records:
  - [1](docs/adr/0001-kafka-instead-of-rabbitmq.md) Kafka instead of RabbitMQ
  - [2](docs/adr/0002-outbox-instead-of-kafka-transactions.md) Outbox and handled ids instead of Kafka transactions
  - [3](docs/adr/0003-edifact-instead-of-x12.md) EDIFACT instead of X12
  - [4](docs/adr/0004-one-service-leads-the-saga.md) One service leads the Saga
  - [5](docs/adr/0005-no-answer-is-not-a-no.md) No answer is not a no
- [Limits](docs/limits.md): what is not built yet, what the Saga relies on, and what the checks do not prove.
- [Development](docs/development.md): the tests, how to look inside while it runs, and how to break it.

## Who wrote what, and licence

AI agents wrote the code, the tests and the documents. Owen Lee decided what to build and how the parts work together. The decisions that shaped the project are in [docs/adr](docs/adr/).

[MIT](LICENSE). The pictures are set in [Barlow](https://github.com/jpt/barlow) and [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono), both under the SIL Open Font License.
