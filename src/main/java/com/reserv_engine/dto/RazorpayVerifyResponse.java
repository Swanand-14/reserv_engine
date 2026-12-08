package com.reserv_engine.dto;

/**
 * CONFIRMED  -> payment captured and reservation created (reservation is set)
 * PROCESSING -> not captured yet; a webhook will complete it (reservation is null)
 */
public record RazorpayVerifyResponse(String status, ReservationResponse reservation) {}