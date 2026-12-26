package dev.owenlee.edisaga.contracts;

/** UNAVAILABLE means that the carrier gave no answer: it may have done what we asked or not. The others are final. */
public enum ShipmentStatus { BOOKED, REFUSED, UNAVAILABLE, CANCELLED }
