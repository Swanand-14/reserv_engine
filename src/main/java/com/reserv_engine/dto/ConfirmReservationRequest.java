package com.reserv_engine.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * [Engine] Request to confirm a Hold into a Reservation.
 *
 * There are deliberately NO prices here: the price locked onto each
 * ReservationLine is computed server-side (HoldPricingService) and must
 * equal what the successful payment was taken for. Older clients that still
 * send "linePrices" are tolerated (ignoreUnknown) but the values are never
 * read.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConfirmReservationRequest(
        String holdId
) {
}
