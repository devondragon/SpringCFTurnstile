package com.digitalsanctuary.cf.test.turnstile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.SocketTimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.digitalsanctuary.cf.turnstile.config.TurnstileConfigProperties;
import com.digitalsanctuary.cf.turnstile.config.TurnstileHealthIndicator;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileConfigurationException;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileNetworkException;
import com.digitalsanctuary.cf.turnstile.exception.TurnstileValidationException;
import com.digitalsanctuary.cf.turnstile.metrics.MicrometerTurnstileMetrics;
import com.digitalsanctuary.cf.turnstile.service.TurnstileValidationService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Exercises the health indicator with real validation counters and simulated Siteverify responses.
 */
class TurnstileHealthIndicatorTest {

    private static final String TOKEN = "01234567890123456789";
    private static final String SUCCESS = """
            {"success":true}
            """;
    private static final String REJECTED = """
            {"success":false,"error-codes":["invalid-input-response"]}
            """;

    private final TurnstileConfigProperties properties = new TurnstileConfigProperties();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private MockRestServiceServer server;
    private TurnstileValidationService validationService;
    private TurnstileHealthIndicator healthIndicator;

    @BeforeEach
    void setUp() {
        properties.setSecret("0x4AAAAAAARealLookingSecretValue");
        properties.setUrl("https://challenges.cloudflare.com/turnstile/v0/siteverify");
        RestClient.Builder client = RestClient.builder();
        server = MockRestServiceServer.bindTo(client).build();
        validationService = new TurnstileValidationService(client.build(), properties, new MicrometerTurnstileMetrics(registry));
        healthIndicator = new TurnstileHealthIndicator(validationService, properties);
    }

    @AfterEach
    void tearDown() {
        registry.close();
        server.verify();
    }

    @Test
    void reportsUsingTestCredentialsTrueWhenServiceDetectsTestCredentials() {
        properties.setSitekey("1x00000000000000000000AA");

        Health health = healthIndicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("usingTestCredentials", true);
    }

    @Test
    void reportsUsingTestCredentialsFalseWhenServiceDetectsRealCredentials() {
        Health health = healthIndicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("usingTestCredentials", false);
    }

    @Test
    void reportsDownWithReasonOnlyWhenSecretIsMissing() {
        properties.setSecret("  ");

        Health health = healthIndicator.health();

        // The missing-secret check returns before the detail chain is built, so the result carries the reason and nothing else -
        // in particular no usingTestCredentials detail.
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsOnlyKeys("reason");
        assertThat(health.getDetails()).containsEntry("reason", "Turnstile secret key is not configured");
    }

    @Test
    void missingUrlIsImmediatelyDownEvenWithoutSamples() {
        properties.setUrl(null);
        Health health = healthIndicator.health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("reason", "Turnstile URL is not configured");
    }

    @Test
    void aSingleShortTokenLeavesHealthUp() {
        assertThat(validationService.validateTurnstileResponse("eighteen-chars-xxx", "192.0.2.1")).isFalse();
        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void invalidTokensStillCountInLifetimeMetricsButDoNotAffectHealth() {
        server.expect(times(25), requestTo(properties.getUrl())).andRespond(withSuccess(REJECTED, MediaType.APPLICATION_JSON));
        for (int i = 0; i < 25; i++) {
            assertThat(validationService.validateTurnstileResponse(null)).isFalse();
            assertThat(validationService.validateTurnstileResponse("  ")).isFalse();
            assertThat(validationService.validateTurnstileResponse("short")).isFalse();
            assertThat(validationService.validateTurnstileResponse(TOKEN)).isFalse();
        }

        Health health = healthIndicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("errorRate", "100.00%").containsEntry("serviceErrorRate", "0.00%")
                .containsEntry("serviceSampleCount", 0);
        assertThat(validationService.getErrorRate()).isEqualTo(100.0);
        assertThat(registry.get("turnstile.validation.requests").counter().count()).isEqualTo(100);
        assertThat(registry.get("turnstile.validation.errors").counter().count()).isEqualTo(100);
        assertThat(registry.get("turnstile.validation.errors.input").counter().count()).isEqualTo(75);
        assertThat(registry.get("turnstile.validation.errors.token").counter().count()).isEqualTo(25);
    }

    @Test
    void waitsForTenServiceSamplesAndAppliesTheConfiguredThresholdStrictly() {
        server.expect(requestTo(properties.getUrl())).andRespond(withException(new SocketTimeoutException()));
        server.expect(times(9), requestTo(properties.getUrl())).andRespond(withSuccess(SUCCESS, MediaType.APPLICATION_JSON));

        assertThatExceptionOfType(TurnstileNetworkException.class)
                .isThrownBy(() -> validationService.validateTurnstileResponseDetailed(TOKEN));
        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.UP);
        validateSuccessfully(8);
        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.UP);
        validateSuccessfully(1);
        Health atThreshold = healthIndicator.health();
        assertThat(atThreshold.getStatus()).isEqualTo(Status.UP);
        assertThat(atThreshold.getDetails()).containsEntry("serviceErrorRate", "10.00%").containsEntry("serviceSampleCount", 10);

        properties.getMetrics().setErrorThreshold(9);
        Health aboveThreshold = healthIndicator.health();
        assertThat(aboveThreshold.getStatus()).isEqualTo(Status.DOWN);
        assertThat(aboveThreshold.getDetails()).containsEntry("usingTestCredentials", false)
                .containsEntry("reason", "Service error rate exceeded threshold: 10.00% > 9%");
    }

    @Test
    void rejectedTokensCannotMaskAnOutageAndRecentSuccessesRestoreHealth() {
        server.expect(requestTo(properties.getUrl())).andRespond(withSuccess()); // empty response
        server.expect(times(9), requestTo(properties.getUrl())).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(times(25), requestTo(properties.getUrl())).andRespond(withSuccess(REJECTED, MediaType.APPLICATION_JSON));
        server.expect(times(18), requestTo(properties.getUrl())).andRespond(withSuccess(SUCCESS, MediaType.APPLICATION_JSON));

        for (int i = 0; i < 10; i++) {
            assertThat(validationService.validateTurnstileResponse(TOKEN)).isFalse();
        }
        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.DOWN);
        for (int i = 0; i < 25; i++) {
            assertThat(validationService.validateTurnstileResponse("short")).isFalse();
            assertThat(validationService.validateTurnstileResponse(TOKEN)).isFalse();
        }
        Health outage = healthIndicator.health();
        assertThat(outage.getStatus()).isEqualTo(Status.DOWN);
        assertThat(outage.getDetails()).containsEntry("serviceErrorRate", "100.00%").containsEntry("serviceSampleCount", 10);

        validateSuccessfully(17);
        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.DOWN);
        validateSuccessfully(1);
        Health recovered = healthIndicator.health();
        assertThat(recovered.getStatus()).isEqualTo(Status.UP);
        assertThat(recovered.getDetails()).containsEntry("serviceErrorRate", "10.00%").containsEntry("serviceSampleCount", 20);
        assertThat(validationService.getErrorRate()).isGreaterThan(10.0);
    }

    @ParameterizedTest
    @CsvSource({"400,invalid-input-secret", "200,missing-input-secret", "200,invalid-input-secret"})
    void secretErrorsCountAsConfigurationFailures(int status, String code) {
        String body = """
                {"success":false,"error-codes":["%s"]}
                """.formatted(code);
        server.expect(times(10), requestTo(properties.getUrl()))
                .andRespond(withStatus(HttpStatus.valueOf(status)).body(body).contentType(MediaType.APPLICATION_JSON));

        for (int i = 0; i < 10; i++) {
            assertThatExceptionOfType(TurnstileConfigurationException.class)
                    .isThrownBy(() -> validationService.validateTurnstileResponseDetailed(TOKEN));
        }
        assertThat(healthIndicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(validationService.getConfigErrorCount()).isEqualTo(10);
        assertThat(validationService.getErrorCount()).isEqualTo(10);
        assertThat(registry.get("turnstile.validation.errors.config").counter().count()).isEqualTo(10);
    }

    @Test
    void internalErrorIsAServiceFailureEvenOnHttpSuccess() {
        server.expect(requestTo(properties.getUrl())).andRespond(withSuccess("""
                {"success":false,"error-codes":["internal-error"]}
                """, MediaType.APPLICATION_JSON));
        assertThatExceptionOfType(TurnstileNetworkException.class)
                .isThrownBy(() -> validationService.validateTurnstileResponseDetailed(TOKEN));
        assertThat(validationService.getNetworkErrorCount()).isEqualTo(1);
        assertThat(validationService.getErrorCount()).isEqualTo(1);
        assertThat(healthIndicator.health().getDetails()).containsEntry("serviceErrorRate", "100.00%")
                .containsEntry("serviceSampleCount", 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-input-response", "missing-input-response", "timeout-or-duplicate"})
    void badRequestWithRecognizedTokenErrorPreservesTheRejectionCode(String code) {
        String body = """
                {"success":false,"error-codes":["%s"]}
                """.formatted(code);
        server.expect(requestTo(properties.getUrl()))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).body(body).contentType(MediaType.APPLICATION_JSON));
        assertThatExceptionOfType(TurnstileValidationException.class)
                .isThrownBy(() -> validationService.validateTurnstileResponseDetailed(TOKEN))
                .satisfies(error -> assertThat(error.getErrorCodes()).containsExactly(code));
        assertThat(validationService.getValidationErrorCount()).isEqualTo(1);
        assertThat(healthIndicator.health().getDetails()).containsEntry("serviceSampleCount", 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not JSON", "{}", SUCCESS})
    void unrecognizedBadRequestRemainsAnHttpFailure(String body) {
        server.expect(requestTo(properties.getUrl()))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).body(body).contentType(MediaType.APPLICATION_JSON));
        assertThatExceptionOfType(TurnstileNetworkException.class)
                .isThrownBy(() -> validationService.validateTurnstileResponseDetailed(TOKEN));
        assertThat(validationService.getNetworkErrorCount()).isEqualTo(1);
        assertThat(healthIndicator.health().getDetails()).containsEntry("serviceSampleCount", 1);
    }

    private void validateSuccessfully(int count) {
        for (int i = 0; i < count; i++) {
            assertThat(validationService.validateTurnstileResponse(TOKEN)).isTrue();
        }
    }
}
