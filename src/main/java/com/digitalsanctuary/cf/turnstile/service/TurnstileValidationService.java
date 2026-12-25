package com.digitalsanctuary.cf.turnstile.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import com.digitalsanctuary.cf.turnstile.config.TurnstileConfigProperties;
import com.digitalsanctuary.cf.turnstile.dto.TurnstileResponse;
import com.digitalsanctuary.cf.turnstile.dto.ValidationResult;
import com.digitalsanctuary.cf.turnstile.dto.ValidationResult.ValidationResultType;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileConfigurationException;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileException;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileNetworkException;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileValidationException;
import com.digitalsanctuary.cf.turnstile.metrics.TurnstileMetrics;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * Service for validating responses from Cloudflare's Turnstile API.
 * <p>
 * This service provides methods to validate Turnstile tokens with the Cloudflare API, handling various error scenarios with appropriate exceptions
 * and detailed validation results. It maintains internal counters for validation attempts, success/failure rates, and response times, and delegates
 * to a {@link com.digitalsanctuary.cf.turnstile.metrics.TurnstileMetrics} implementation (Micrometer-backed or no-op) for external metric recording.
 * </p>
 */
@Slf4j
public class TurnstileValidationService {
    private static final String UNKNOWN = "unknown";
    private static final int MIN_TOKEN_LENGTH = 20;

    /**
     * Cloudflare's published test sitekeys. Depending on the key these always pass (1x), always fail (2x), or force an interactive challenge (3x).
     */
    private static final Set<String> CLOUDFLARE_TEST_SITEKEYS = Set.of("1x00000000000000000000AA",
            "2x00000000000000000000AB", "1x00000000000000000000BB", "2x00000000000000000000BB",
            "3x00000000000000000000FF");

    /**
     * Cloudflare's published test secrets. Depending on the secret these always pass (1x), always fail (2x), or report a spent token (3x).
     */
    private static final Set<String> CLOUDFLARE_TEST_SECRETS = Set.of("1x0000000000000000000000000000000AA",
            "2x0000000000000000000000000000000AA", "3x0000000000000000000000000000000AA");

    private final RestClient turnstileRestClient;
    private final TurnstileConfigProperties properties;
    private final TurnstileMetrics metrics;
    private final ServiceHealthWindow serviceHealth = new ServiceHealthWindow(System::nanoTime);

    // Internal counters (always active, independent of Micrometer)
    private final LongAdder validationCount = new LongAdder();
    private final LongAdder successCount = new LongAdder();
    private final LongAdder errorCount = new LongAdder();
    private final LongAdder networkErrorCount = new LongAdder();
    private final LongAdder configErrorCount = new LongAdder();
    private final LongAdder validationErrorCount = new LongAdder();
    private final LongAdder inputErrorCount = new LongAdder();
    private final AtomicLong lastResponseTime = new AtomicLong();
    private final AtomicLong totalResponseTime = new AtomicLong();
    private final AtomicLong responseCount = new AtomicLong();

    /**
     * Constructor for TurnstileValidationService.
     *
     * @param turnstileRestClient the RestClient to use for making requests to the Turnstile API
     * @param properties the TurnstileConfigProperties to use for configuration
     * @param metrics the TurnstileMetrics implementation for recording metrics
     */
    public TurnstileValidationService(@Qualifier("turnstileRestClient") RestClient turnstileRestClient,
            TurnstileConfigProperties properties, TurnstileMetrics metrics) {
        this.turnstileRestClient = turnstileRestClient;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * Method called after the bean is initialized. Logs the resolved Turnstile configuration.
     * <p>
     * Configuration problem reporting (missing secret or URL, Cloudflare test credentials in use) lives in
     * {@link com.digitalsanctuary.cf.turnstile.config.TurnstileStartupReporter}, which is registered unconditionally so those checks still run when a
     * consuming application supplies its own {@code TurnstileValidationService} bean.
     * </p>
     */
    @PostConstruct
    public void onStartup() {
        log.info("TurnstileValidationService started");
        log.info("Turnstile URL: {}", properties.getUrl());
        log.info("Turnstile Sitekey: {}", properties.getSitekey());
        log.info("Turnstile Secret: {}", properties.getSecret() != null && !properties.getSecret().isBlank() ? "[CONFIGURED]" : "[NOT CONFIGURED]");
        log.info("Turnstile Metrics enabled: {}", properties.getMetrics().isEnabled());
        log.info("Turnstile Health Check enabled: {}", properties.getMetrics().isHealthCheckEnabled());
    }

    /**
     * Returns true when the configured sitekey or secret is one of Cloudflare's published test
     * credentials (see https://developers.cloudflare.com/turnstile/troubleshooting/testing/).
     * Such credentials make validation always pass or always fail, depending on the key, so they
     * must never be used in production.
     *
     * @return true if the configured credentials are Cloudflare test credentials
     */
    public boolean isUsingTestCredentials() {
        return isTestCredentials(properties.getSitekey(), properties.getSecret());
    }

    /**
     * Returns true when the supplied sitekey or secret is one of Cloudflare's published test
     * credentials (see https://developers.cloudflare.com/turnstile/troubleshooting/testing/).
     * Such credentials make validation always pass or always fail, depending on the key, so they
     * must never be used in production. Both arguments are null-safe.
     *
     * @param sitekey the configured Turnstile sitekey, may be null
     * @param secret the configured Turnstile secret, may be null
     * @return true if either value is a Cloudflare test credential
     */
    public static boolean isTestCredentials(String sitekey, String secret) {
        return (sitekey != null && CLOUDFLARE_TEST_SITEKEYS.contains(sitekey))
                || (secret != null && CLOUDFLARE_TEST_SECRETS.contains(secret));
    }

    /**
     * Validates the Turnstile response token. Convenience method without remote IP.
     *
     * @param token the response token to be validated.
     * @return true if the response is valid and successful, false otherwise.
     */
    public boolean validateTurnstileResponse(String token) {
        return validateTurnstileResponse(token, null);
    }

    /**
     * Validates the Turnstile response token. Returns boolean and handles exceptions internally.
     *
     * @param token the response token to be validated.
     * @param remoteIp the remote IP address of the client (optional).
     * @return true if the response is valid and successful, false otherwise.
     */
    public boolean validateTurnstileResponse(String token, String remoteIp) {
        try {
            ValidationResult result = validateTurnstileResponseDetailed(token, remoteIp);
            return result.isSuccess();
        } catch (TurnstileException e) {
            log.debug("Turnstile validation failed: {}", e.getClass().getSimpleName());
            return false;
        } catch (Exception e) {
            log.error("Unexpected error during Turnstile validation: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * Validates the Turnstile response token. Convenience method without remote IP.
     *
     * @param token the response token to be validated.
     * @return a ValidationResult object with detailed information about the validation outcome.
     * @throws TurnstileConfigurationException if the service is not properly configured
     * @throws TurnstileNetworkException if a network error occurs or Cloudflare reports an internal error
     * @throws TurnstileValidationException if the token is rejected by Cloudflare
     */
    public ValidationResult validateTurnstileResponseDetailed(String token) {
        return validateTurnstileResponseDetailed(token, null);
    }

    /**
     * Validates the Turnstile response token with detailed results and typed exceptions.
     *
     * @param token the response token to be validated.
     * @param remoteIp the remote IP address of the client (optional).
     * @return a ValidationResult object with detailed information about the validation outcome.
     * @throws TurnstileConfigurationException if the service is not properly configured
     * @throws TurnstileNetworkException if a network error occurs or Cloudflare reports an internal error
     * @throws TurnstileValidationException if the token is rejected by Cloudflare
     */
    public ValidationResult validateTurnstileResponseDetailed(String token, String remoteIp) {
        long startTime = System.currentTimeMillis();
        validationCount.increment();
        metrics.recordValidation();

        if (token == null) {
            log.warn("Turnstile validation failed: token cannot be null");
            recordError(ValidationResultType.INPUT_ERROR);
            return ValidationResult.inputError("Token cannot be null");
        }

        if (token.isEmpty() || token.isBlank()) {
            log.warn("Turnstile validation failed: token cannot be empty or blank");
            recordError(ValidationResultType.INPUT_ERROR);
            return ValidationResult.inputError("Token cannot be empty or blank");
        }

        if (token.length() < MIN_TOKEN_LENGTH) {
            log.warn("Turnstile validation failed: token appears to be too short to be valid (length: {})", token.length());
            recordError(ValidationResultType.INPUT_ERROR);
            return ValidationResult.inputError("Token is too short to be valid (length: " + token.length() + ")");
        }

        String cleanRemoteIp = remoteIp;
        if (cleanRemoteIp != null && (cleanRemoteIp.isEmpty() || cleanRemoteIp.isBlank())) {
            log.warn("Turnstile validation: ignoring empty or blank remoteIp");
            cleanRemoteIp = null;
        }

        if (properties.getSecret() == null || properties.getSecret().isBlank()) {
            String msg = "Turnstile secret key is not configured";
            log.error(msg);
            recordError(ValidationResultType.CONFIGURATION_ERROR);
            throw new TurnstileConfigurationException(msg);
        }

        if (properties.getUrl() == null || properties.getUrl().isBlank()) {
            String msg = "Turnstile URL is not configured";
            log.error(msg);
            recordError(ValidationResultType.CONFIGURATION_ERROR);
            throw new TurnstileConfigurationException(msg);
        }

        Map<String, String> requestBody = new HashMap<>();
        requestBody.put("secret", properties.getSecret());
        requestBody.put("response", token);
        Optional.ofNullable(cleanRemoteIp).ifPresent(ip -> requestBody.put("remoteip", ip));

        log.trace("Making request to Cloudflare Turnstile API at: {}", properties.getUrl());

        try {
            TurnstileResponse response = executeValidationRequest(requestBody);
            if (response == null) {
                log.warn("Turnstile API returned null response");
                recordError(ValidationResultType.NETWORK_ERROR);
                return ValidationResult.networkError("Cloudflare returned an empty response");
            }
            if (!response.isSuccess()) {
                throw recordSiteverifyFailure(response.getErrorCodes(), null);
            }
            log.debug("Turnstile validation successful");
            successCount.increment();
            serviceHealth.record(ValidationResultType.SUCCESS);
            metrics.recordSuccess();
            return ValidationResult.success();
        } finally {
            long elapsed = System.currentTimeMillis() - startTime;
            lastResponseTime.set(elapsed);
            totalResponseTime.addAndGet(elapsed);
            responseCount.incrementAndGet();
            try {
                metrics.recordResponseTime(elapsed);
            } catch (Exception metricsEx) {
                log.warn("Failed to record response time metric; validation result is unaffected: {}", metricsEx.getMessage(), metricsEx);
            }
        }
    }

    private TurnstileResponse executeValidationRequest(Map<String, String> requestBody) {
        try {
            return turnstileRestClient.post().uri(properties.getUrl())
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(requestBody).retrieve().body(TurnstileResponse.class);
        } catch (HttpClientErrorException e) {
            throw recordSiteverifyFailure(readErrorCodes(e), e);
        } catch (HttpServerErrorException e) {
            log.error("Server error during Turnstile validation: {}", e.getStatusCode());
            recordError(ValidationResultType.NETWORK_ERROR);
            throw new TurnstileNetworkException("Server error: " + e.getStatusCode(), e);
        } catch (ResourceAccessException e) {
            log.error("Network error during Turnstile validation: {}", e.getMessage(), e);
            recordError(ValidationResultType.NETWORK_ERROR);
            throw new TurnstileNetworkException("Network error: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            log.error("Unexpected {} during Turnstile validation", e.getClass().getSimpleName());
            recordError(ValidationResultType.NETWORK_ERROR);
            throw new TurnstileNetworkException("Unexpected error during Turnstile validation", e);
        }
    }

    private List<String> readErrorCodes(HttpClientErrorException error) {
        if (error.getStatusCode() == HttpStatus.BAD_REQUEST) {
            try {
                TurnstileResponse response = error.getResponseBodyAs(TurnstileResponse.class);
                if (response != null && !response.isSuccess()) {
                    return response.getErrorCodes();
                }
            } catch (RestClientException | IllegalStateException ignored) {
                // A non-Siteverify response or a custom client without a decoder is still an HTTP failure.
            }
        }
        return List.of();
    }

    private TurnstileException recordSiteverifyFailure(List<String> errorCodes, HttpClientErrorException httpError) {
        List<String> codes = errorCodes == null ? List.of() : errorCodes;
        if (codes.contains("invalid-input-secret") || codes.contains("missing-input-secret")) {
            log.error("Cloudflare rejected the Turnstile secret");
            recordError(ValidationResultType.CONFIGURATION_ERROR);
            return new TurnstileConfigurationException("Cloudflare rejected the Turnstile secret", httpError);
        }
        if (codes.contains("internal-error")) {
            log.error("Cloudflare reported an internal error");
            recordError(ValidationResultType.NETWORK_ERROR);
            return new TurnstileNetworkException("Cloudflare reported an internal error", httpError);
        }
        // Keep the existing token-rejection fallback for a negative Siteverify result. An HTTP error
        // needs an explicit token code before it can be excluded from service health.
        if (httpError == null || codes.contains("invalid-input-response") || codes.contains("missing-input-response")
                || codes.contains("timeout-or-duplicate")) {
            recordError(ValidationResultType.INVALID_TOKEN);
            return new TurnstileValidationException("Token validation failed", codes);
        }
        log.error("Client error during Turnstile validation: {}", httpError.getStatusCode());
        recordError(ValidationResultType.NETWORK_ERROR);
        return new TurnstileNetworkException("Client error: " + httpError.getStatusCode(), httpError);
    }

    private void recordError(ValidationResultType resultType) {
        errorCount.increment();
        serviceHealth.record(resultType);
        metrics.recordError(resultType);

        switch (resultType) {
            case NETWORK_ERROR -> networkErrorCount.increment();
            case CONFIGURATION_ERROR -> configErrorCount.increment();
            case INVALID_TOKEN -> validationErrorCount.increment();
            case INPUT_ERROR -> inputErrorCount.increment();
            default -> { }
        }
    }

    /**
     * Gets the total number of validation attempts.
     *
     * @return total number of validation attempts
     */
    public long getValidationCount() {
        return validationCount.sum();
    }

    /**
     * Gets the number of successful validations.
     *
     * @return number of successful validations
     */
    public long getSuccessCount() {
        return successCount.sum();
    }

    /**
     * Gets the number of failed validations.
     *
     * @return number of failed validations
     */
    public long getErrorCount() {
        return errorCount.sum();
    }

    /**
     * Gets the number of network errors.
     *
     * @return number of network errors
     */
    public long getNetworkErrorCount() {
        return networkErrorCount.sum();
    }

    /**
     * Gets the number of configuration errors.
     *
     * @return number of configuration errors
     */
    public long getConfigErrorCount() {
        return configErrorCount.sum();
    }

    /**
     * Gets the number of validation errors (invalid tokens).
     *
     * @return number of validation errors
     */
    public long getValidationErrorCount() {
        return validationErrorCount.sum();
    }

    /**
     * Gets the number of input validation errors.
     *
     * @return number of input validation errors
     */
    public long getInputErrorCount() {
        return inputErrorCount.sum();
    }

    /**
     * Gets the time of the last response in milliseconds.
     *
     * @return time of last response in milliseconds
     */
    public long getLastResponseTime() {
        return lastResponseTime.get();
    }

    /**
     * Gets the average response time in milliseconds.
     *
     * @return average response time in milliseconds, or 0 if no responses yet
     */
    public double getAverageResponseTime() {
        long count = responseCount.get();
        return count > 0 ? (double) totalResponseTime.get() / count : 0;
    }

    /**
     * Gets the error rate as a percentage of total validation attempts.
     *
     * @return error rate as a percentage (0-100), or 0 if no attempts yet
     */
    public double getErrorRate() {
        long total = validationCount.sum();
        return total > 0 ? (double) errorCount.sum() * 100 / total : 0;
    }

    /**
     * Returns the most recent 20 service outcomes within the last five minutes as a single snapshot.
     * Input errors and rejected tokens are excluded from both the failure count and the sample size.
     *
     * @return recent service statistics, independent of the lifetime {@link #getErrorRate()}
     */
    public ServiceHealth getServiceHealth() {
        return serviceHealth.snapshot();
    }

    /**
     * Recent service statistics for health checks.
     *
     * @param sampleCount number of successes, network errors and configuration errors
     * @param errorRate percentage of those samples that were errors, or zero for an empty sample
     */
    public record ServiceHealth(int sampleCount, double errorRate) {
    }

    /**
     * Gets the Turnstile Sitekey.
     *
     * @return the Turnstile Sitekey.
     * @deprecated Use {@link #getTurnstileSitekey()} instead. Will be removed in a future version.
     */
    @Deprecated
    public String getTurnsiteSitekey() {
        return getTurnstileSitekey();
    }

    /**
     * Gets the Turnstile Sitekey.
     *
     * @return the Turnstile Sitekey
     */
    public String getTurnstileSitekey() {
        return properties.getSitekey();
    }

    /**
     * Gets the client IP address from the ServletRequest.
     *
     * @param request the ServletRequest.
     * @return the client IP address.
     */
    public String getClientIpAddress(ServletRequest request) {
        if (request instanceof HttpServletRequest httpRequest) {
            String[] headers = {"X-Forwarded-For", "Proxy-Client-IP", "WL-Proxy-Client-IP", "HTTP_CLIENT_IP", "HTTP_X_FORWARDED_FOR"};
            for (String header : headers) {
                String ipHeaderValue = httpRequest.getHeader(header);
                if (ipHeaderValue == null || ipHeaderValue.isBlank()) {
                    continue;
                }
                String candidate = ipHeaderValue.split(",", 2)[0].trim();
                if (!candidate.isEmpty() && !UNKNOWN.equalsIgnoreCase(candidate)) {
                    return candidate;
                }
            }
        }
        return request.getRemoteAddr();
    }
}
