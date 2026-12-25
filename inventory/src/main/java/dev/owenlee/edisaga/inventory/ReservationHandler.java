package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.SetReservation;
import org.springframework.stereotype.Service;

@Service
class ReservationHandler {
  /** Makes this order's reservation exactly what the command says, all or nothing, and answers on inventory.replies. */
  void handle(Envelope<SetReservation> command) {
    throw new UnsupportedOperationException("Not written yet");
  }
}
