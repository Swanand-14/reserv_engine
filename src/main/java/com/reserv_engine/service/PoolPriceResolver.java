package com.reserv_engine.service;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * [Engine] Port: where the Engine gets the authoritative per-unit price of a
 * ResourcePool. The Engine deliberately owns no pricing data, and must never
 * depend on an App layer (dependency direction is Booking -> Engine), so the
 * App layer supplies an implementation of this interface (see
 * booking.service.TicketTierPoolPriceResolver).
 *
 * Prices are ALWAYS resolved server-side through this port. No client-supplied
 * amount or price may reach a Payment or a ReservationLine.
 *
 * Returns empty when the pool has no price configured. Callers must treat
 * that as "not sellable" (fail closed), never as "free".
 */
public interface PoolPriceResolver {

    Optional<BigDecimal> unitPrice(String resourcePoolId);
}
