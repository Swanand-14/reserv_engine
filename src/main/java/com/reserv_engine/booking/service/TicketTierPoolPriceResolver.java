package com.reserv_engine.booking.service;

import com.reserv_engine.booking.entity.TicketTier;
import com.reserv_engine.booking.repository.TicketTierRepository;
import com.reserv_engine.service.PoolPriceResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * [Booking] Supplies the Engine's PoolPriceResolver port from TicketTier.
 * A pool with no TicketTier is simply unpriced (empty) — the Engine treats
 * that as not sellable.
 */
@Component
public class TicketTierPoolPriceResolver implements PoolPriceResolver {

    private final TicketTierRepository ticketTierRepository;

    public TicketTierPoolPriceResolver(TicketTierRepository ticketTierRepository) {
        this.ticketTierRepository = ticketTierRepository;
    }

    @Override
    public Optional<BigDecimal> unitPrice(String resourcePoolId) {
        return ticketTierRepository.findByResourcePoolId(resourcePoolId).map(TicketTier::getPrice);
    }
}
