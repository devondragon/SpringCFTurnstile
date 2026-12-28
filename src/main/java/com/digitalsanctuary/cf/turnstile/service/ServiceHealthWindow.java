package com.digitalsanctuary.cf.turnstile.service;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import com.digitalsanctuary.cf.turnstile.dto.ValidationResult.ValidationResultType;
import com.digitalsanctuary.cf.turnstile.service.TurnstileValidationService.ServiceHealth;

/**
 * Tracks recent service outcomes independently of lifetime validation metrics.
 * Expiring samples on reads allows a host taken out of rotation to recover without new requests.
 */
final class ServiceHealthWindow {

    private static final int MAX_SAMPLES = 20;
    private static final long MAX_AGE_NANOS = Duration.ofMinutes(5).toNanos();

    private final Deque<Sample> samples = new ArrayDeque<>(MAX_SAMPLES);
    private final ReentrantLock lock = new ReentrantLock();
    private final LongSupplier nanoTime;

    ServiceHealthWindow(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    void record(ValidationResultType result) {
        if (result != ValidationResultType.SUCCESS && result != ValidationResultType.NETWORK_ERROR
                && result != ValidationResultType.CONFIGURATION_ERROR) {
            return;
        }
        lock.lock();
        try {
            if (samples.size() == MAX_SAMPLES) {
                samples.removeFirst();
            }
            samples.addLast(new Sample(nanoTime.getAsLong(), result != ValidationResultType.SUCCESS));
        } finally {
            lock.unlock();
        }
    }

    ServiceHealth snapshot() {
        lock.lock();
        try {
            long now = nanoTime.getAsLong();
            while (!samples.isEmpty() && now - samples.getFirst().timeNanos() >= MAX_AGE_NANOS) {
                samples.removeFirst();
            }
            long failures = samples.stream().filter(Sample::failed).count();
            double rate = samples.isEmpty() ? 0 : failures * 100.0 / samples.size();
            return new ServiceHealth(samples.size(), rate);
        } finally {
            lock.unlock();
        }
    }

    private record Sample(long timeNanos, boolean failed) {
    }
}
