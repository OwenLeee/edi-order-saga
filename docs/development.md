# Development

## Tests

```sh
export JAVA_HOME=...      # a JDK 25
export DOCKER_HOST="$(docker context inspect -f '{{.Endpoints.docker.Host}}')"
./mvnw verify
```

The tests use a real PostgreSQL and a real Kafka in containers, not imitations. The second line is only needed when your
Docker does not listen on `/var/run/docker.sock`.

## Look inside while it runs

| Command | What it does |
|---|---|
| `./demo status` | the numbers: files, orders, transports, answers, and what is stuck |
| `./demo show NORTHLINE PO-1-00040` | what happened to one order |
| `./demo dead-letters` | the messages that nobody could handle; `resend` sends them back |
| `./demo logs order` | follows the log of a service |
| `./demo ui` | starts Kafka UI on http://localhost:27080, to read the topics |
| `./demo translator stop` | stops the translation of orders; `start` lets it go on |
| `./demo down --images` | removes everything, and the images it has built as well |
| `./demo help` | all commands |

PostgreSQL listens on `127.0.0.1:27432` with the databases `gateway`, `orders`, `inventory` and `shipment`. Connect as
`demo_reader`: it needs no password and can only read. Kafka listens on `127.0.0.1:27092`.

## Make other orders

`./demo send --pos 500 --bad 3 --seed 2` makes 500 other orders. The same seed always gives the same PO numbers,
articles and quantities. A running system knows them already, so take another seed each time, or start again with
`./demo down` and `./demo up`.

`--per-file` sets how many orders go into a file, and `--retailer` sends all of them from one retailer.
`--retailer NORTHLINE --cancel-in 60` makes orders whose cancel date is the first full minute that is at least 60 seconds
away.

## Send a file of your own

Write it into `data/inbox/NORTHLINE` under another name, for example `orders.edi.tmp`, and rename it to `orders.edi`
when it is complete. The gateway leaves names alone that do not end with `.edi`, and it takes a file that has not
changed for a second as complete.

The files in `data/archive` show what a good one looks like. The sender in the UNB line must be the name of the folder,
the cancel date must be in the future, and the PO number must be new. The articles are HA-1001 to HA-1020.

## Make the carrier misbehave

`./demo carrier refuseEvery=5 delayMs=300` sets exactly these faults, `./demo carrier normal` takes all of them away,
and `./demo carrier` shows what is set and what the carrier has counted. "Every 5" means the orders whose PO number is a
multiple of 5, so it is always the same ones.

| Name | What the carrier does |
|---|---|
| `delayMs` | every answer takes this long; 50 at the start |
| `refuseEvery` | says no: "no truck on that day" |
| `ignoreEvery` | neither books nor answers |
| `answerLateEvery` | books at once, but answers only after 10 seconds, when we have hung up |
| `bookLateEvery` | keeps working on it, and books 5 seconds after our cancellation |
| `failCancels` | fails so many cancellations of each booking first |
| `failAll` | with `true`: answers everything with an error |

With `ignoreEvery` and `bookLateEvery` an order stays open until its cancel date, and that is the day after tomorrow,
but `./demo reconcile` gives up after 5 minutes. So send such orders with `--retailer NORTHLINE --cancel-in 60`.

After a restart the carrier behaves again, and still knows its bookings.

## Break it

| Name | What goes wrong | What must be true afterwards |
|---|---|---|
| `bad-message` | 3 of 30 orders are wrong | only those 3 are refused |
| `same-file-twice` | our receipt gets lost, and the retailer sends the same file again under another name | still 10 orders, and the receipt is written again |
| `same-po-two-files` | an order arrives twice while the first is in progress, and once more with another quantity | one order; the two equal ones get the same answer, the other one is turned down |
| `translator-stopped` | files are taken in, but nothing translates them | all 20 are reported as overdue, and are finished once it runs again |
| `kill-inventory` | `inventory` dies, and half of 100 orders arrive while it is dead | all 100 are confirmed |
| `kill-order` | `order` dies while 100 orders are on their way | all 100 are confirmed |
| `kill-shipment` | `shipment` dies after the carrier has booked, and before it could write that down | 30 orders, 30 bookings |
| `kafka-restart` | Kafka is away for 20 seconds | all 100 are confirmed |
| `restart-across-cancel-date` | `order` is down when the cancel date passes; 16 of 20 orders were booked in time | those 16 are confirmed, the other 4 undone |
| `slow-consumer` | Kafka takes a slow `shipment` for dead, and a second one gets the same messages | 60 orders, 60 bookings |
| `poison-message` | one message makes `inventory` fail each time | the others go on; after the repair it is sent back and handled |
| `carrier-rejects` | the carrier says no to every fifth order | 10 of 50 are undone, 40 bookings are left |
| `carrier-booked-but-timeout` | it books, but every fifth answer comes too late | 20 orders, 20 bookings, although 4 were asked for again |
| `carrier-ignores-some` | it never answers for every fifth order | 4 of 20 are undone after their cancel date |
| `carrier-cancel-fails` | it never answers for every fifth order, and then each cancellation fails twice | the same |
| `carrier-books-late` | it finishes 4 bookings after the cancellation | the late bookings are cancelled again |
| `carrier-down` | it is down for a minute, in three different ways | no order is cancelled, all 60 are confirmed |

Each script also checks that the fault really happened, and fails when it did not. `./demo break all` runs all of them,
each from a clean start, and each ends with `./demo reconcile`. It removes the running system and its data first, and
takes 20 to 30 minutes. `./demo break kill-order carrier-down` runs only these two.
