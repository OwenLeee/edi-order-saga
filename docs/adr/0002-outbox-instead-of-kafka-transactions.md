# 2. Outbox and handled ids instead of Kafka transactions

**Question.** A service changes its database and sends a message about it. It can die at any moment. How do we make sure
that never only one of the two happens, and that nothing is done twice?

**Decision.** Four rules for every service:

1. The change, the messages to send (table `outbox`) and the id of the message just handled (table `processed_message`)
   are saved in one database transaction. A separate loop sends the outbox to Kafka, in order for each PO.
2. Kafka hears that a message is done only after that transaction. If the service dies before, the message comes again.
3. A message id that was handled before is skipped.
4. A command says what the result must be ("the reservation is 10"), not what to add, and it has a version. A smaller
   version is ignored. The same version gets the same answer again.

**Why.** A Kafka transaction covers only what happens inside Kafka. It does not reach PostgreSQL, where the orders and
the stock are, nor any system outside.

**What else was possible**

- *Kafka transactions.* The step between Kafka and the database would stay unprotected, so we would need these rules
  anyway.
- *Saving first and then sending, without an outbox.* If the service dies in between, the order is saved and nobody
  hears of it. That is the silent loss that this project wants to rule out.
- *Debezium*, which reads the changes from the database log and sends them. One more system to run, and nothing here
  needs it.

**What it costs**

- A message can be sent twice, so every consumer must keep rule 3. Forgetting it is a mistake that only shows when
  something breaks; that is why the tests send messages twice.
- Each message is written to the database before it is sent, and waits up to 50 ms for the next round of the loop.
- Only one loop per database sends at a time.
- Sent messages and handled ids are not deleted yet, so both tables keep growing.
