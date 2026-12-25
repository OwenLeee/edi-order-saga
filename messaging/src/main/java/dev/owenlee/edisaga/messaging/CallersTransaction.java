package dev.owenlee.edisaga.messaging;

import org.springframework.transaction.support.TransactionSynchronizationManager;

final class CallersTransaction {

  private CallersTransaction() {}

  static void require(String what) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(what + " needs a database transaction, and there is none");
    }
  }
}
