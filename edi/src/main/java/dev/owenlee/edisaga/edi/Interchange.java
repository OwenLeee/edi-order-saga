package dev.owenlee.edisaga.edi;

/** The envelope of an EDI file: who sent it, to whom, and the sender's own number for it. */
public record Interchange(String sender, String recipient, String controlReference) {}
