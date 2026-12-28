# Spring Cloudflare Turnstile Service

[![Maven Central](https://img.shields.io/maven-central/v/com.digitalsanctuary/ds-spring-cf-turnstile.svg)](https://central.sonatype.com/artifact/com.digitalsanctuary/ds-spring-cf-turnstile)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Java Version](https://img.shields.io/badge/Java-17%2B-brightgreen)](https://www.oracle.com/java/technologies/javase/jdk17-archive-downloads.html)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.x-6DB33F)](https://spring.io/projects/spring-boot)

## Overview

Cloudflare's Turnstile Service is a captcha-like bot detection and mitigation service that helps protect your website from malicious traffic. This library provides a Spring Boot service that integrates with Cloudflare's Turnstile Service to protect your website from bots. It provides a simple and easy-to-use interface for configuring and using the Turnstile Service in your Spring Boot application.

Read more about Cloudflare's Turnstile Service [here](https://www.cloudflare.com/products/turnstile/).

You will need a Cloudflare Account, and to create a Turnstile Widget for your site, which will give you a Site Key and Secret to use with this library.


## Features

- Easy configuration using Spring Boot's `application.yml` or `application.properties`.
- Handles API requests and responses seamlessly.
- Provides a simple interface validating Cloudflare Turnstile tokens.
- Includes monitoring and metrics via Spring Actuator integration.
- Health checks based on configuration and recent Turnstile validation results.
- Detailed validation statistics for operational visibility.


## Getting Started

### Prerequisites

- Java 17 or later
- Gradle 8.10.1 or Maven 3.8.1+
- Cloudflare Turnstile Site Key and Secret

### Version Compatibility

Choose the library version based on your Spring Boot version:

| Library Version | Spring Boot | Status |
|----------------|-------------|--------|
| 2.1.x          | 4.0.x       | Current |
| 1.3.x          | 3.5.x       | Maintenance |

### Quick Start

The library is available through the Maven Central Repository. You can include it in your Spring Boot project using either Maven or Gradle.

#### Maven

Add the following dependency to your `pom.xml`:

```xml
<dependency>
    <groupId>com.digitalsanctuary</groupId>
    <artifactId>ds-spring-cf-turnstile</artifactId>
    <version>2.1.0</version>
</dependency>
```

#### Gradle

Add the following dependency to your `build.gradle`:

```groovy
dependencies {
    implementation 'com.digitalsanctuary:ds-spring-cf-turnstile:2.1.0'
}
```

### Configuration

Configure the library using the `application.yml` file located in

`src/main/resources`

You need to setup your Turnstile Site Key and Secret in the `application.yml` file.

```yaml
ds:
  cf:
    turnstile:
      sitekey: # Turnstile Site Key
      secret: # Turnstile Secret
      url: https://challenges.cloudflare.com/turnstile/v0/siteverify  # API endpoint (optional, this is the default)
      connect-timeout: 5   # Connection timeout in seconds (optional, default: 5)
      read-timeout: 10     # Read timeout in seconds (optional, default: 10)
      # Optional monitoring configuration
      metrics:
        enabled: true
        health-check-enabled: true
        error-threshold: 10
      # Optional filter configuration (only needed if using TurnstileCaptchaFilter)
      login:
        enabled: true                     # Creates the TurnstileCaptchaFilter bean. Defaults to false;
                                          # unless this is true the filter bean is not created at all
                                          # (changed in 2.1.0), and injecting it fails startup.
        submission-path: /login           # Path to intercept (default: /login)
        redirect-url: /login?error=captcha # Redirect URL on failure
      token:
        parameter-name: cf-turnstile-response  # Token parameter name (default)
```



### Simple Example Usage

#### Front End

To add Cloudflare Turnstile to your website, include the following script in your HTML:

```html
<script src="https://challenges.cloudflare.com/turnstile/v0/api.js" defer></script>
```

Add the Turnstile widget to your form with the `cf-turnstile` class and the `data-sitekey` attribute set to your Turnstile Site Key:

```html
<form id="login-form" action="/login" method="post">
    <input type="email" name="email" placeholder="Email" required>
    <div class="cf-turnstile" data-sitekey="$YOUR_SITE_KEY"></div>
    <button type="submit">Login</button>
</form>
```

If you are using Thymeleaf, you can use the following code:

```html
<form id="login-form" action="#" th:action="@{/login}" method="post">
    <input type="email" name="email" placeholder="Email" required>
    <div class="cf-turnstile" th:data-sitekey="${@turnstileValidationService.getTurnstileSitekey()}"></div>
    <button type="submit">Login</button>
</form>
```

And the site key will be automatically populated from the `application.yml` file.



#### Back End

Use the `TurnstileValidationService` to validate Turnstile tokens from your Controller:

The Turnstile token is passed as a request parameter named `cf-turnstile-response`. You can access the token by adding a `@RequestParam` annotation to your controller method.

```java
@RequestParam(name = "cf-turnstile-response", required = true) String turnstileResponse
```

Here's a complete example:

```java
import com.digitalsanctuary.cf.turnstile.service.TurnstileValidationService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Controller
@RequiredArgsConstructor
public class LoginController {

    private final TurnstileValidationService turnstileValidationService;
    private final UserService userService;

    @PostMapping("/login")
    public String login(Model model,
                      @RequestParam String email,
                      @RequestParam(name = "cf-turnstile-response", required = true) String turnstileResponse,
                      HttpServletRequest request) {

        // Get the client IP address (recommended for security)
        String clientIpAddress = turnstileValidationService.getClientIpAddress(request);

        // Validate the Turnstile response token
        boolean turnstileValid = turnstileValidationService.validateTurnstileResponse(turnstileResponse, clientIpAddress);

        if (!turnstileValid) {
            log.warn("Turnstile validation failed for login request with email: {}", email);
            model.addAttribute("error", "Security verification failed. Please try again.");
            return "login";
        }

        // Handle the login process normally
        if (userService.authenticateUser(email)) {
            return "redirect:/dashboard";
        } else {
            model.addAttribute("error", "Invalid login credentials");
            return "login";
        }
    }
}
```

#### Alternative Method (Without IP)

If you don't need to validate the client IP address, you can use the simplified method:

```java
boolean turnstileValid = turnstileValidationService.validateTurnstileResponse(turnstileResponse);
```

#### Test Credentials Detection

`TurnstileValidationService.isUsingTestCredentials()` returns `true` when the configured sitekey or secret
matches one of [Cloudflare's published test credentials](https://developers.cloudflare.com/turnstile/troubleshooting/testing/).
Those credentials always pass (or always fail, depending on which test key you use) and provide no real bot
protection. If test credentials are detected, the service also logs a WARN banner at startup, so an
always-pass test key left in a production configuration doesn't go unnoticed.


## Security Best Practices

When integrating Cloudflare Turnstile into your application, keep these security considerations in mind:

1. **Protect your secret key**: Never expose your Turnstile Secret key in client-side code or public repositories.

2. **Always validate on the server**: Never rely solely on client-side validation. Always validate Turnstile tokens on your server.

3. **Use IP validation**: When possible, include the client's IP address in the validation request for an additional layer of security.

4. **Implement proper error handling**: Don't provide detailed error messages to users that could reveal implementation details.

5. **Add rate limiting**: Consider implementing rate limiting on endpoints that use Turnstile validation to prevent abuse.

6. **Monitor validation failures**: Track and alert on unusual patterns of validation failures, which could indicate an attack.

## Monitoring and Metrics

SpringCFTurnstile includes comprehensive monitoring and metrics capabilities through Spring Boot Actuator integration.

### Available Metrics

The following metrics are automatically collected and can be accessed through Spring Boot Actuator:

- `turnstile.validation.requests`: Total number of validation requests
- `turnstile.validation.success`: Number of successful validations
- `turnstile.validation.errors`: Number of failed validations
- `turnstile.validation.errors.network`: Network-related errors
- `turnstile.validation.errors.config`: Configuration errors
- `turnstile.validation.errors.token`: Invalid token errors
- `turnstile.validation.errors.input`: Input validation errors
- `turnstile.validation.response.time`: Response time metrics for Turnstile API calls

### Health Check Endpoint

The Turnstile indicator in `/actuator/health` reports `DOWN` immediately if the secret or API URL is missing.
Otherwise it uses recent validation results. Reading the health endpoint does not call Cloudflare.

The indicator keeps the latest 20 successful validations, network failures, or configuration failures
from the last five minutes. Once there are at least 10 such results, it reports `DOWN` if the percentage
of failures **exceeds** `error-threshold` (default 10%). One failure in 10 leaves the indicator `UP`.
New successes can bring the rate back down. Old results expire even if traffic stops.

Missing, blank, short, and Cloudflare-rejected tokens stay out of both the failure count and the sample size.
They cannot trigger or hide an outage. Cloudflare's [Siteverify error codes](https://developers.cloudflare.com/turnstile/get-started/server-side-validation/#error-codes-reference)
for missing or invalid secrets count as configuration failures, and `internal-error` counts as a network failure.

When Actuator exposes details, `serviceErrorRate` and `serviceSampleCount` show the recent sample, even before
it reaches 10 results. The existing `errorRate` detail, `getErrorRate()`, and aggregate Micrometer counters
still include every validation attempt since startup, including rejected tokens.

### Configuration

Metrics and monitoring can be configured in your `application.yml`:

```yaml
ds:
  cf:
    turnstile:
      metrics:
        # Enable/disable metrics collection
        enabled: true
        # Enable/disable health check endpoint
        health-check-enabled: true
        # Report DOWN above this service error percentage
        error-threshold: 10
```

### Integration with Monitoring Systems

The metrics can be integrated with monitoring systems such as Prometheus, Grafana, and others through standard Spring Boot Actuator endpoints.

Spring Boot Actuator and Micrometer are **optional**. The library works without them — internal counters (validation count, error rate, response time) are always active regardless. Micrometer metrics and the health check endpoint are only registered when Actuator is on the classpath.

To enable full Micrometer metrics and the health endpoint, include Spring Boot Actuator:

```groovy
implementation 'org.springframework.boot:spring-boot-starter-actuator'
```

## Architecture

Spring Cloudflare Turnstile uses Spring Boot's auto-configuration to seamlessly integrate with your application:

1. **Auto-configuration**: The library is automatically configured when included in your Spring Boot application.

2. **Configuration Properties**: Properties are loaded from your application configuration files.

3. **Service Layer**: The `TurnstileValidationService` provides methods for validating tokens and retrieving configuration.

4. **HTTP Client**: Uses Spring's `RestClient` to communicate with Cloudflare's API.

5. **Metrics Layer**: Metrics collection through Micrometer and Spring Boot Actuator.

6. **Health Indicators**: Configuration checks and recent service error rates.

7. **DTO Layer**: Response objects map directly to Cloudflare's API responses.

## Optional: Configuring Turnstile Captcha Filter with Spring Security

This project provides an optional helper component, **TurnstileCaptchaFilter**, which can be used to add Turnstile captcha validation to your Spring Security Form Login flow.

As of 2.1.0, this filter is opt-in: it is only registered when `ds.cf.turnstile.login.enabled=true`. Previously it registered automatically whenever the library was on the classpath. If you rely on this filter, set `ds.cf.turnstile.login.enabled=true` when upgrading.

### Configuration

Configure the following properties in your `application.properties` or `application.yml`:

```properties
ds.cf.turnstile.login.enabled=true
ds.cf.turnstile.login.submission-path=/login
ds.cf.turnstile.login.redirect-url=/login?error=captcha
ds.cf.turnstile.token.parameter-name=cf-turnstile-response
```

The camelCase forms (`submissionPath`, `redirectUrl`, `parameterName`) used in earlier README versions still bind via Spring's relaxed binding, so existing configuration keeps working.

### Integration with Spring Security

To use the filter with form login, add it to your security configuration before the default authentication filter. The `TurnstileCaptchaFilter` bean only exists when `ds.cf.turnstile.login.enabled=true`, so autowiring it as shown below requires that property to be set:

```java
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                             TurnstileCaptchaFilter turnstileCaptchaFilter) throws Exception {
        http
            // Add the Turnstile captcha filter before the default authentication filter
            .addFilterBefore(turnstileCaptchaFilter, UsernamePasswordAuthenticationFilter.class)
            .formLogin(form -> form
                .loginPage("/login")
                .defaultSuccessUrl("/home")
                .failureUrl("/login?error") // You might handle errors differently
            )
            .authorizeHttpRequests(auth -> auth
                .anyRequest().authenticated()
            );
        return http.build();
    }
}
```

### Notes

- The filter checks if the request's servlet path matches the configured login submission path and that the HTTP method is POST.
- It validates the captcha token (expected to be sent under the configured parameter name) using the TurnstileValidationService.
- On a successful captcha validation, the request continues through the filter chain. Otherwise, it logs a warning and redirects to the login page.
- This component is opt-in: it is not registered unless `ds.cf.turnstile.login.enabled=true`. If you do not require captcha validation for your login flow, leave this property unset (or `false`) and the filter will not be created.

## Contributing

Contributions are welcome! Please see [CONTRIBUTING.md](CONTRIBUTING.md) for details on how to contribute to this project.

## License

This project is licensed under the Apache License 2.0. See the [LICENSE](http://www.apache.org/licenses/LICENSE-2.0) file for details.

## Contact

For questions or support, please open an issue on the [GitHub repository](https://github.com/devondragon/SpringCFTurnstile/issues).
