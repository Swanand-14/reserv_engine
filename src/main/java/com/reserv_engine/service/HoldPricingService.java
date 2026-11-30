package com.reserv_engine.service;

import com.reserv_engine.entity.Hold;
import com.reserv_engine.entity.HoldLine;
import com.reserv_engine.exception.ResourceConflictException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * [Engine] Computes what a Hold costs, entirely server-side, from
 * PoolPriceResolver. Single source of truth for both the amount a payment
 * is created for and the price locked onto each ReservationLine, so the two
 * cannot diverge and neither can be influenced by the client.
 *
 * Must be called inside a transaction that can read hold.getHoldLines().
 *
 * Fails closed: a Hold with no lines, or a line whose pool has no positive
 * price, cannot be priced (ResourceConflictException -> 409).
 */
@Service
@RequiredArgsConstructor
public class HoldPricingService {

    private final PoolPriceResolver poolPriceResolver;

    public record PricedHold(Map<String, BigDecimal> lineTotalsByHoldLineId, BigDecimal total) {}

    public PricedHold price(Hold hold) {
        if (hold.getHoldLines().isEmpty()) {
            throw new ResourceConflictException("Hold has no lines, cannot be priced: " + hold.getId());
        }

        Map<String, BigDecimal> unitPriceByPoolId = new HashMap<>();
        Map<String, BigDecimal> lineTotals = new LinkedHashMap<>();
        BigDecimal total = BigDecimal.ZERO;

        for (HoldLine line : hold.getHoldLines()) {
            String poolId = line.getResourcePool().getId(); // proxy id access only, no query
            BigDecimal unitPrice = unitPriceByPoolId.computeIfAbsent(poolId, id ->
                    poolPriceResolver.unitPrice(id)
                            .orElseThrow(() -> new ResourceConflictException(
                                    "No price configured for resource pool " + id
                                            + ", cannot price Hold " + hold.getId())));
            if (unitPrice.signum() <= 0) {
                throw new ResourceConflictException(
                        "Non-positive price configured for resource pool " + poolId
                                + ", cannot price Hold " + hold.getId());
            }

            BigDecimal lineTotal = unitPrice
                    .multiply(BigDecimal.valueOf(line.getQuantity()))
                    .setScale(2, RoundingMode.HALF_UP);
            lineTotals.put(line.getId(), lineTotal);
            total = total.add(lineTotal);
        }

        return new PricedHold(lineTotals, total.setScale(2, RoundingMode.HALF_UP));
    }
}
