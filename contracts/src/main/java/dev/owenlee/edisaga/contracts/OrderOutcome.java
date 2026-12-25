package dev.owenlee.edisaga.contracts;

/** How an order ended, for one EDI message. The reason is null unless the status is REJECTED. */
public record OrderOutcome(OutcomeStatus status, String reason) {}
