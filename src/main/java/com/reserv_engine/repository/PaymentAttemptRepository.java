package com.reserv_engine.repository;

import com.reserv_engine.core.domain.PaymentAttemptStatus;
import com.reserv_engine.entity.PaymentAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, String> {

    // Idempotency check: a retried request with the same key resolves to
    // the existing PaymentAttempt instead of creating a duplicate. Same
    // pattern as HoldRepository.findByIdempotencyKey.
    Optional<PaymentAttempt> findByIdempotencyKey(String idempotencyKey);

    // Used to enforce "at most one SUCCESS per Hold" before creating or
    // resolving a new attempt against that Hold.
    Optional<PaymentAttempt> findByHoldIdAndStatus(String holdId, PaymentAttemptStatus status);

    Optional<PaymentAttempt> findByRazorpayOrderId(String razorpayOrderId);

    // Scalar projection: used for the ownership check before any entity is loaded.
    @Query("select a.holdId from PaymentAttempt a where a.razorpayOrderId = :orderId")
    Optional<String> findHoldIdByRazorpayOrderId(@Param("orderId") String orderId);

    // True only if this attempt is already settled by exactly this Razorpay payment.
    boolean existsByIdAndStatusAndRazorpayPaymentId(
            String id, PaymentAttemptStatus status, String razorpayPaymentId);

    // Compare-and-set: PENDING -> SUCCESS in ONE atomic statement. The database arbitrates
// concurrent callers: exactly one gets 1 row updated, the rest get 0.
    @Transactional
    @Modifying
    @Query(value = """
        UPDATE payment_attempt
           SET status = 'SUCCESS', razorpay_payment_id = :paymentId, version = version + 1
         WHERE id = :id AND status = 'PENDING'
        """, nativeQuery = true)
    int markCaptured(@Param("id") String id, @Param("paymentId") String paymentId);

}