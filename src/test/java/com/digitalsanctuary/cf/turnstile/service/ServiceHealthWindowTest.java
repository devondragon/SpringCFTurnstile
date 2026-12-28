package com.digitalsanctuary.cf.turnstile.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.digitalsanctuary.cf.turnstile.dto.ValidationResult.ValidationResultType;
import com.digitalsanctuary.cf.turnstile.service.TurnstileValidationService.ServiceHealth;

/** Tests the time boundary without a real wait or requests to Cloudflare. */
class ServiceHealthWindowTest {

    @Test
    void idleHealthChecksExpireOnlySamplesAtLeastFiveMinutesOld() {
        AtomicLong now = new AtomicLong();
        ServiceHealthWindow window = new ServiceHealthWindow(now::get);
        window.record(ValidationResultType.NETWORK_ERROR);
        window.record(ValidationResultType.CONFIGURATION_ERROR);
        now.set(Duration.ofMinutes(1).toNanos());
        window.record(ValidationResultType.SUCCESS);
        window.record(ValidationResultType.SUCCESS);

        now.set(Duration.ofMinutes(5).toNanos() - 1);
        assertThat(window.snapshot()).isEqualTo(new ServiceHealth(4, 50.0));
        now.incrementAndGet();
        assertThat(window.snapshot()).isEqualTo(new ServiceHealth(2, 0.0));
        now.set(Duration.ofMinutes(6).toNanos());
        assertThat(window.snapshot()).isEqualTo(new ServiceHealth(0, 0.0));
    }
}
