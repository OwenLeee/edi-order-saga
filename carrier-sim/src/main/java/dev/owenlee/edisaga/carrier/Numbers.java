package dev.owenlee.edisaga.carrier;

/**
 * What the carrier has counted. All but the first begin at 0 with every start.
 *
 * @param repeatedRequests booking requests whose key it knew already
 * @param failedCancels    cancellations that failed because of {@link Faults#failCancels}
 * @param lateBookings     bookings that were made after their cancellation, because of {@link Faults#bookLateEvery}
 */
public record Numbers(long activeBookings, long repeatedRequests, long failedCancels, long lateBookings) {}
