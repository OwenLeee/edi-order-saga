# 1. Kafka instead of RabbitMQ

**Question.** The services talk only through a message broker. Which one?

**Decision.** Kafka. Every topic has 6 partitions, and the key of every message is the retailer and the PO number.

**Why**

- Messages about one PO keep their order, while different POs can be handled at the same time, by up to 6
  consumers. The key gives us both. For now every service reads each topic with one consumer.
- A message is not gone once it has been read. The original EDI messages stay in `edi.messages.raw` for 7 days, so after
  a mistake in the translation they can be read again from an older position.

Speed is not a reason. Both brokers can handle this amount.

**What else was possible**

- *RabbitMQ with an ordinary queue.* It hands out messages one by one and has retries and dead letters built in, which
  we now arrange ourselves. But several consumers on one queue have no guaranteed order, and a message that was
  confirmed is deleted.
- *Kafka share groups*, ready for use since Kafka 4.2. They make Kafka work like a queue, and give up the order too.

**What it costs**

- Retries and dead letters are our own work: `ListenerErrorHandler`, and one dead-letter topic per consumer group.
- A message that fails holds up the others on its partition until its three tries are over, also those about other POs.
- At most 6 consumers of a group can work at the same time, one per partition.
