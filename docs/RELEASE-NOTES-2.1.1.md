# 2.1.1

This patch fixes [#133](https://github.com/devondragon/SpringCFTurnstile/issues/133). A single invalid token could make a healthy application's `/actuator/health` endpoint return HTTP 503. Missing, malformed, expired, and rejected tokens still fail validation, but they no longer affect service health.

## Upgrading from 2.1.0

Use `com.digitalsanctuary:ds-spring-cf-turnstile:2.1.1`. If you disabled the indicator as a workaround, remove `ds.cf.turnstile.metrics.health-check-enabled=false` to restore it.

- A missing secret or API URL still makes the indicator report `DOWN` immediately.
- The indicator considers up to 20 successes, network failures, and configuration failures from the past five minutes. Once there are at least 10 results, the failure rate must **exceed** `ds.cf.turnstile.metrics.error-threshold` to report `DOWN`. At the default 10%, one failure in ten leaves the service `UP`. Old results expire even if traffic stops.
- Actuator details now include `serviceErrorRate` and `serviceSampleCount`. The existing `errorRate`, `getErrorRate()`, and aggregate Micrometer counters still cover all attempts since startup. Custom services that replace validation can override `getServiceHealth()` to supply their own health sample.

## Detailed validation

Applications that catch exceptions from `validateTurnstileResponseDetailed()` should check their handlers. Missing or invalid Siteverify secrets now raise `TurnstileConfigurationException`. Cloudflare's `internal-error` raises `TurnstileNetworkException`, including on HTTP 200. An HTTP 400 with a recognized token rejection code raises `TurnstileValidationException`. The error counters by type follow these classifications. The boolean API still returns `false` in all three cases.

This release was built with Spring Boot 4.2.0 and tested on Java 17 and 21.

[Full comparison with 2.1.0](https://github.com/devondragon/SpringCFTurnstile/compare/2.1.0...2.1.1)
