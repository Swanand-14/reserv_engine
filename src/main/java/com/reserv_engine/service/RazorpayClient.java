package com.reserv_engine.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.reserv_engine.exception.PaymentGatewayException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Slf4j
@Component
public class RazorpayClient {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RazorpayOrder(String id, long amount, String currency, String status) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RazorpayPayment(
            String id,
            @JsonProperty("order_id") String orderId,
            long amount,
            String currency,
            String status) {
    }

    private final RestClient restClient;
    private final boolean configured;

    public RazorpayClient(
            @Value("${razorpay.key-id:}") String keyId,
            @Value("${razorpay.key-secret:}") String keySecret,
            @Value("${razorpay.base-url:https://api.razorpay.com/v1}") String baseUrl) {

        this.configured = !keyId.isBlank() && !keySecret.isBlank();

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(10));

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory);
        if (configured) {
            builder.defaultHeaders(headers -> headers.setBasicAuth(keyId, keySecret));
        }
        this.restClient = builder.build();
    }

    public RazorpayOrder createOrder(long amountPaise, String currency, String receipt) {
        if (!configured) {
            throw new PaymentGatewayException(
                    "Payments are not configured (missing Razorpay credentials)");
        }
        try {
            RazorpayOrder order = restClient.post()
                    .uri("/orders")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("amount", amountPaise, "currency", currency, "receipt", receipt))
                    .retrieve()
                    .body(RazorpayOrder.class);
            if (order == null || order.id() == null || order.id().isBlank()) {
                throw new PaymentGatewayException("Razorpay returned an invalid order response");
            }
            return order;
        } catch (RestClientResponseException e) {
            log.warn("Razorpay order creation rejected: status={} body={}",
                    e.getStatusCode(), e.getResponseBodyAsString());
            throw new PaymentGatewayException(
                    "Razorpay rejected the order request (HTTP " + e.getStatusCode().value() + ")", e);
        } catch (RestClientException e) {
            log.warn("Razorpay order creation failed: {}", e.toString());
            throw new PaymentGatewayException("Could not reach Razorpay to create the order", e);
        }
    }

    public RazorpayPayment fetchPayment(String paymentId) {
        if (!configured) {
            throw new PaymentGatewayException(
                    "Payments are not configured (missing Razorpay credentials)");
        }
        try {
            RazorpayPayment payment = restClient.get()
                    .uri("/payments/{id}", paymentId)
                    .retrieve()
                    .body(RazorpayPayment.class);
            if (payment == null || payment.id() == null || payment.id().isBlank()) {
                throw new PaymentGatewayException("Razorpay returned an invalid payment response");
            }
            return payment;
        } catch (RestClientResponseException e) {
            log.warn("Razorpay payment fetch rejected: status={} body={}",
                    e.getStatusCode(), e.getResponseBodyAsString());
            throw new PaymentGatewayException(
                    "Razorpay rejected the payment lookup (HTTP " + e.getStatusCode().value() + ")", e);
        } catch (RestClientException e) {
            log.warn("Razorpay payment fetch failed: {}", e.toString());
            throw new PaymentGatewayException("Could not reach Razorpay to check the payment", e);
        }
    }
}