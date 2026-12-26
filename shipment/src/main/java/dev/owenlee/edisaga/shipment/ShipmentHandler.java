package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.Outbox;
import dev.owenlee.edisaga.messaging.ProcessedMessages;
import dev.owenlee.edisaga.shipment.Shipment.Status;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every decision about transports is made here and nowhere else.
 *
 * <p>The carrier is slow, so no transaction and no database connection may wait for it. A command is handled in three
 * parts: write down what we are about to do, call the carrier, save what it said. If the program stops in between, the
 * message comes again and the carrier is asked again, with the same key.
 */
@Service
class ShipmentHandler {

  static final String CONSUMER = "shipment";

  private final ProcessedMessages processed;
  private final Shipments shipments;
  private final Outbox outbox;
  private final Carrier carrier;
  private final TransactionTemplate transaction;

  ShipmentHandler(ProcessedMessages processed, Shipments shipments, Outbox outbox, Carrier carrier,
                  PlatformTransactionManager transactions) {
    this.processed = processed;
    this.shipments = shipments;
    this.outbox = outbox;
    this.carrier = carrier;
    this.transaction = new TransactionTemplate(transactions);
  }

  void book(Envelope<BookShipment> command) {
    Optional<UUID> key = transaction.execute(t -> beginToBook(command));
    if (key.isPresent()) {
      finish(command, carrier.book(key.get(), command.retailer(), command.poNumber(), command.body().pieces()));
    }
  }

  void cancel(Envelope<CancelShipment> command) {
    Optional<UUID> key = transaction.execute(t -> beginToCancel(command));
    if (key.isPresent()) {
      finish(command, carrier.cancel(key.get()));
    }
  }

  /** The key to call the carrier with; empty when there is nothing to call it for. */
  private Optional<UUID> beginToBook(Envelope<BookShipment> command) {
    Optional<Shipment> last = lastUnlessDone(command);
    if (last.isEmpty()) {
      return Optional.empty();
    }
    if (last.get().bookingKey() != null && last.get().version() < command.version()) {
      throw new IllegalArgumentException(command.key() + " has a transport already, and changing it is not possible");
    }
    UUID key = keyFor(command);
    shipments.update(command.retailer(), command.poNumber(), command.version(), Status.BOOKING, key);
    return Optional.of(key);
  }

  private Optional<UUID> beginToCancel(Envelope<CancelShipment> command) {
    Optional<Shipment> last = lastUnlessDone(command);
    if (last.isEmpty()) {
      return Optional.empty();
    }
    Shipment shipment = last.get();
    if (shipment.bookingKey() == null) {
      end(command, Status.CANCELLED, shipment);
      return Optional.empty();
    }
    if (shipment.status() == Status.BOOKED && !isTooLate(shipment.bookedAt(), command.body().unlessBookedBy())) {
      // The date that has passed is no reason to undo what was done before it. The order did not know about it yet.
      end(command, Status.BOOKED, shipment);
      return Optional.empty();
    }
    // Also when we do not know whether it was booked: no answer does not mean no booking.
    shipments.update(command.retailer(), command.poNumber(), command.version(), Status.CANCELLING,
        shipment.bookingKey());
    return Optional.of(shipment.bookingKey());
  }

  private static boolean isTooLate(Instant bookedAt, Instant unlessBookedBy) {
    return unlessBookedBy == null || bookedAt.isAfter(unlessBookedBy);
  }

  /** What we have about the order, locked; empty when this command is done, has been answered again, or is too old. */
  private Optional<Shipment> lastUnlessDone(Envelope<?> command) {
    if (processed.seen(CONSUMER, command.messageId())) {
      return Optional.empty();
    }
    Shipment last = shipments.lock(command.retailer(), command.poNumber());
    boolean sameAgain = command.version() == last.version() && last.status().isFinal();
    if (command.version() < last.version() || sameAgain) {
      processed.firstTime(CONSUMER, command.messageId());
      if (sameAgain) {
        reply(command, last.result());
      }
      return Optional.empty();
    }
    // The id is not remembered yet. If we stop during the call, this message must come again.
    return Optional.of(last);
  }

  /** The command is done without the carrier. */
  private void end(Envelope<?> command, Status status, Shipment shipment) {
    processed.firstTime(CONSUMER, command.messageId());
    shipments.update(command.retailer(), command.poNumber(), command.version(), status, shipment.bookingKey());
    reply(command, new Shipment(command.version(), status, shipment.bookingKey(), shipment.carrierReference(),
        shipment.bookedAt(), shipment.reason()).result());
  }

  private void finish(Envelope<?> command, ShipmentResult result) {
    transaction.executeWithoutResult(t -> {
      Shipment now = shipments.lock(command.retailer(), command.poNumber());
      // Whether we have seen the id does not matter here. Two consumers can hold the same message, and the final answer
      // of one must count although the other one, which heard nothing, was faster.
      processed.firstTime(CONSUMER, command.messageId());
      if (now.version() != command.version() || now.status().isFinal()) {
        return;
      }
      if (result.status() != ShipmentStatus.UNAVAILABLE) {
        shipments.save(command.retailer(), command.poNumber(), result);
      }
      reply(command, result);
    });
  }

  /** The same for every try of a command, so that the carrier books it only once. */
  private static UUID keyFor(Envelope<BookShipment> command) {
    return UUID.nameUUIDFromBytes((command.key() + ":" + command.version()).getBytes(StandardCharsets.UTF_8));
  }

  private void reply(Envelope<?> command, ShipmentResult result) {
    outbox.add(Topics.SHIPMENT_REPLIES, Envelope.of(command.retailer(), command.poNumber(), command.version(),
        command.ediMessageId(), result));
  }
}
