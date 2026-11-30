import { apiFetch } from "./client";

// Matches com.reserv_engine.dto.PaymentAttemptResponse exactly. There's no
// real payment gateway wired in — simulateSuccess is how the caller tells
// this mock step what outcome to record. The amount is NEVER sent: the
// server computes it from the hold, and returns it here for display only.
export interface PaymentAttemptResponse {
  id: string;
  holdId: string;
  status: string;
  amount: number;
  createdAt: string;
}

export function attemptPayment(
  holdId: string,
  simulateSuccess: boolean
): Promise<PaymentAttemptResponse> {
  return apiFetch<PaymentAttemptResponse>("/api/v1/payment-attempts", {
    method: "POST",
    body: JSON.stringify({ holdId, idempotencyKey: crypto.randomUUID(), simulateSuccess }),
  });
}