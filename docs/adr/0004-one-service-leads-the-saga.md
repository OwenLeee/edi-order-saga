# 4. One service leads the Saga

**Question.** An order needs stock from one service and a transport from another. There is no transaction across both,
so when the second step fails, the first one has to be undone. Who knows what comes next, and with which tool?

**Decision.** The order service leads. It sends commands ("reserve", "book", "cancel", "release"), waits for the
replies, and decides. The steps are a table in our own code: `Saga` says which state follows on which event, and nothing
else decides that. Only an order that arrives after its cancel date is turned down before it gets that far.

**Why**

- The whole path of an order can be read in one place, and tested row by row without starting anything.
- One row in one database says where an order stands. `./demo show` prints its history, and one query finds every order
  that has been waiting too long.
- The other two services stay simple. They know nothing about each other, or about why something is undone.
- There are seven states. That is few enough for code of our own, and that code shows what an engine would do for us:
  a state, a version for each command, a time to look again, and undo steps that are never given up.

**What else was possible**

- *Every service reacts to events of the others.* No leader, and one message fewer for each step. But then the order of
  the steps is written nowhere, "undo" is spread over three services, and nobody notices when an order stands still.
- *An engine such as Temporal.* It remembers the steps, waits and repeats, and it is the better choice once there are
  many such processes, or steps that change every month. For one process with two steps it is another server with
  a database of its own that has to run, and what happens would be hidden from people who read this repository.

**What it costs**

- The order service has to be up for any order to move on. While it is down, nothing is decided. Nothing is lost either,
  as long as it is back within the 7 days that Kafka keeps messages.
- Waiting, repeating and versions are our own code (`OrderFlow`, `OrderWatch`), and so are their mistakes.
- A new step means a new state, new rows in the table, and a migration for the orders that are open at that moment.
