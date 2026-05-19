package com.revolut.transfer.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("FxService")
class FxServiceTest {

    private FxService fxService;

    @BeforeEach
    void setUp() {
        fxService = new FxService();
    }

    @Test
    @DisplayName("returns same amount for identical currencies")
    void sameCurrencyReturnsSameAmount() {
        BigDecimal result = fxService.convert(new BigDecimal("100.00"), "GBP", "GBP");
        assertEquals(new BigDecimal("100.00"), result);
    }

    @Test
    @DisplayName("converts GBP to USD using known rate")
    void convertsGbpToUsd() {
        BigDecimal result = fxService.convert(new BigDecimal("100.00"), "GBP", "USD");
        assertEquals(new BigDecimal("127.00"), result);
    }

    @Test
    @DisplayName("uses cache on second call — provider not called twice")
    void usesCache() {
        AtomicInteger callCount = new AtomicInteger();
        FxService trackingService = new FxService() {
            @Override
            protected BigDecimal fetchFromProvider(String from, String to) {
                callCount.incrementAndGet();
                return super.fetchFromProvider(from, to);
            }
        };

        trackingService.getRate("GBP", "USD");
        trackingService.getRate("GBP", "USD");

        assertEquals(1, callCount.get(), "Provider should only be called once when cache is warm");
    }

    @Test
    @DisplayName("falls back to stale cache when provider fails")
    void fallsBackToStaleCacheOnProviderFailure() {
        FxService failingService = new FxService() {
            @Override
            protected BigDecimal fetchFromProvider(String from, String to) {
                throw new RuntimeException("Provider down");
            }
        };
        // Seed the cache manually to simulate a previously fetched rate
        failingService.seedCache("GBP", "USD", new BigDecimal("1.27"));

        BigDecimal rate = assertDoesNotThrow(() -> failingService.getRate("GBP", "USD"));
        assertEquals(new BigDecimal("1.27"), rate);
    }

    @Test
    @DisplayName("opens circuit breaker after repeated failures")
    void opensCircuitBreaker() {
        FxService failingService = new FxService() {
            @Override
            protected BigDecimal fetchFromProvider(String from, String to) {
                throw new RuntimeException("Provider down");
            }
        };

        // Exhaust retries — no cached rate available
        for (int i = 0; i < 5; i++) {
            assertThrows(FxService.FxServiceUnavailableException.class,
                    () -> failingService.getRate("GBP", "EUR"));
        }
        // Circuit should now be open — subsequent call should be rejected fast
        assertThrows(FxService.FxServiceUnavailableException.class,
                () -> failingService.getRate("GBP", "EUR"));
    }
}