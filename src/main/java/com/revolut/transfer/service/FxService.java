package com.revolut.transfer.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * FX rate service with:
 *  - In-memory cache (TTL-based)
 *  - Stale-rate fallback when the external provider fails
 *  - Simple circuit breaker to stop hammering a dead provider
 *
 * In production: replace fetchFromProvider() with an HTTP call to
 * an FX provider (e.g. OpenExchangeRates), and back the cache with Redis.
 */
public class FxService {

    private static final Logger log = Logger.getLogger(FxService.class.getName());
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final Duration CIRCUIT_BREAKER_TIMEOUT = Duration.ofSeconds(30);
    private static final int FAILURE_THRESHOLD = 3;

    // Cache entry: rate + timestamp
    private static final class CacheEntry {
        final BigDecimal rate;
        final Instant cachedAt;
        CacheEntry(BigDecimal rate) { this.rate = rate; this.cachedAt = Instant.now(); }
        boolean isExpired() { return Instant.now().isAfter(cachedAt.plus(CACHE_TTL)); }
    }

    private final Map<String, CacheEntry> rateCache = new ConcurrentHashMap<>();

    // Circuit breaker state
    private volatile int consecutiveFailures = 0;
    private volatile Instant circuitOpenedAt = null;

    /**
     * Convert an amount from sourceCurrency to targetCurrency.
     * Falls back to stale cache if provider is unavailable.
     */
    public BigDecimal convert(BigDecimal amount, String fromCurrency, String toCurrency) {
        if (fromCurrency.equalsIgnoreCase(toCurrency)) return amount;

        BigDecimal rate = getRate(fromCurrency, toCurrency);
        return amount.multiply(rate).setScale(2, RoundingMode.HALF_EVEN);
    }

    public BigDecimal getRate(String fromCurrency, String toCurrency) {
        String key = cacheKey(fromCurrency, toCurrency);
        CacheEntry cached = rateCache.get(key);

        if (cached != null && !cached.isExpired()) {
            return cached.rate;
        }

        if (isCircuitOpen()) {
            log.warning("Circuit open — using stale FX rate for " + key);
            if (cached != null) return cached.rate;  // stale fallback
            throw new FxServiceUnavailableException("FX service unavailable and no cached rate for " + key);
        }

        try {
            BigDecimal rate = fetchFromProvider(fromCurrency, toCurrency);
            rateCache.put(key, new CacheEntry(rate));
            resetCircuitBreaker();
            return rate;
        } catch (Exception e) {
            recordFailure();
            log.warning("FX provider failed (" + consecutiveFailures + " consecutive failures): " + e.getMessage());
            if (cached != null) {
                log.warning("Falling back to stale rate for " + key + " cached at " + cached.cachedAt);
                return cached.rate;
            }
            throw new FxServiceUnavailableException("FX service unavailable and no cached rate for " + key, e);
        }
    }

    private boolean isCircuitOpen() {
        if (circuitOpenedAt == null) return false;
        if (Instant.now().isAfter(circuitOpenedAt.plus(CIRCUIT_BREAKER_TIMEOUT))) {
            log.info("Circuit breaker half-open — allowing probe request");
            circuitOpenedAt = null;
            return false;
        }
        return true;
    }

    private synchronized void recordFailure() {
        consecutiveFailures++;
        if (consecutiveFailures >= FAILURE_THRESHOLD) {
            circuitOpenedAt = Instant.now();
            log.severe("Circuit breaker OPEN after " + consecutiveFailures + " failures");
        }
    }

    private synchronized void resetCircuitBreaker() {
        consecutiveFailures = 0;
        circuitOpenedAt = null;
    }

    /**
     * Stub — replace with real HTTP call in production.
     * E.g. GET https://api.exchangeratesapi.io/v1/latest?base=GBP&symbols=USD
     */
    protected BigDecimal fetchFromProvider(String from, String to) {
        // Hardcoded rates for demo / tests to override
        Map<String, BigDecimal> rates = Map.of(
                "GBP_USD", new BigDecimal("1.27"),
                "USD_GBP", new BigDecimal("0.79"),
                "GBP_EUR", new BigDecimal("1.17"),
                "EUR_GBP", new BigDecimal("0.85"),
                "USD_EUR", new BigDecimal("0.92"),
                "EUR_USD", new BigDecimal("1.09")
        );
        BigDecimal rate = rates.get(cacheKey(from, to));
        if (rate == null) throw new IllegalArgumentException("No rate for " + from + "/" + to);
        return rate;
    }

    private String cacheKey(String from, String to) {
        return from.toUpperCase() + "_" + to.toUpperCase();
    }

    // For testing
    void seedCache(String from, String to, BigDecimal rate) {
        rateCache.put(cacheKey(from, to), new CacheEntry(rate));
    }

    public static class FxServiceUnavailableException extends RuntimeException {
        public FxServiceUnavailableException(String message) { super(message); }
        public FxServiceUnavailableException(String message, Throwable cause) { super(message, cause); }
    }
}