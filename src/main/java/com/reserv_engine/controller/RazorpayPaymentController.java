package com.reserv_engine.controller;

import com.reserv_engine.dto.CreateRazorpayOrderRequest;
import com.reserv_engine.dto.RazorpayOrderResponse;
import com.reserv_engine.security.OwnershipGuard;
import com.reserv_engine.security.SecurityUtils;
import com.reserv_engine.service.RazorpayPaymentService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/payments/razorpay")
@RequiredArgsConstructor
public class RazorpayPaymentController {

    private final RazorpayPaymentService razorpayPaymentService;
    private final OwnershipGuard ownershipGuard;

    @PostMapping("/order")
    @PreAuthorize("isAuthenticated()")
    public RazorpayOrderResponse createOrder(@RequestBody CreateRazorpayOrderRequest request) {
        ownershipGuard.assertOwnsHold(request.holdId(), SecurityUtils.currentUserId());
        return razorpayPaymentService.createOrder(request.holdId());
    }
}