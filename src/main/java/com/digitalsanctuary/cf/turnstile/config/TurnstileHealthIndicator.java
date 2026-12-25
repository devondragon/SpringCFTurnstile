package com.digitalsanctuary.cf.turnstile.config;

import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import com.digitalsanctuary.cf.turnstile.service.TurnstileValidationService;
import com.digitalsanctuary.cf.turnstile.service.TurnstileValidationService.ServiceHealth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Health indicator for the Cloudflare Turnstile service.
 * <p>
 * Checks local configuration and compares recent network and configuration failures to the
 * configured threshold. Invalid tokens affect lifetime metrics only. Checking health never contacts Cloudflare.
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "ds.cf.turnstile.metrics", name = "health-check-enabled", havingValue = "true", matchIfMissing = true)
public class TurnstileHealthIndicator implements HealthIndicator {

    private static final int MIN_SERVICE_SAMPLES = 10;

    private final TurnstileValidationService validationService;
    private final TurnstileConfigProperties properties;

    @Override
    public Health health() {
        try {
            // Check if the service is properly configured
            if (properties.getSecret() == null || properties.getSecret().isBlank()) {
                return Health.down().withDetail("reason", "Turnstile secret key is not configured").build();
            }

            if (properties.getUrl() == null || properties.getUrl().isBlank()) {
                return Health.down().withDetail("reason", "Turnstile URL is not configured").build();
            }

            ServiceHealth service = validationService.getServiceHealth();
            int errorThreshold = properties.getMetrics().getErrorThreshold();

            Health.Builder builder = Health.up()
                    .withDetail("url", properties.getUrl())
                    .withDetail("validationCount", validationService.getValidationCount())
                    .withDetail("successCount", validationService.getSuccessCount())
                    .withDetail("errorCount", validationService.getErrorCount())
                    .withDetail("errorRate", String.format(Locale.ROOT, "%.2f%%", validationService.getErrorRate()))
                    .withDetail("serviceErrorRate", String.format(Locale.ROOT, "%.2f%%", service.errorRate()))
                    .withDetail("serviceSampleCount", service.sampleCount())
                    .withDetail("responseTimeAvg", String.format(Locale.ROOT, "%.2fms", validationService.getAverageResponseTime()))
                    .withDetail("usingTestCredentials", validationService.isUsingTestCredentials());

            if (service.sampleCount() >= MIN_SERVICE_SAMPLES && service.errorRate() > errorThreshold) {
                return builder.down().withDetail("reason", String.format(Locale.ROOT,
                        "Service error rate exceeded threshold: %.2f%% > %d%%", service.errorRate(), errorThreshold)).build();
            }

            return builder.build();
        } catch (Exception e) {
            log.error("Error checking Turnstile service health", e);
            return Health.down(e).withDetail("reason", "Error checking service health: " + e.getMessage()).build();
        }
    }
}
