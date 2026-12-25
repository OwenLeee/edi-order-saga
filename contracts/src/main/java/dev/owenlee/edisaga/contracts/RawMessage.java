package dev.owenlee.edisaga.contracts;

/** One message as the retailer wrote it. The text is a complete interchange that holds only this message. */
public record RawMessage(String messageType, String text) {}
