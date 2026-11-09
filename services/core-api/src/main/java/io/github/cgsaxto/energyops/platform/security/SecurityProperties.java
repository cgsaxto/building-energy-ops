package io.github.cgsaxto.energyops.platform.security;

import java.net.URI;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Token validation settings.
 *
 * <p>The JWK set URI and the expected issuer are configured separately on purpose: inside Docker
 * Compose, core-api fetches keys from {@code http://keycloak:8080/...}, while tokens are issued for
 * the browser-facing URL {@code http://localhost:8180/...}.
 *
 * @param jwkSetUri where to fetch the realm's signing keys
 * @param issuer    the exact {@code iss} claim tokens must carry
 * @param audience  the {@code aud} value tokens must contain (prevents tokens minted for other clients being replayed here)
 */
@Validated
@ConfigurationProperties("energyops.security")
public record SecurityProperties(@NotNull URI jwkSetUri, @NotBlank String issuer, @NotBlank String audience) {
}
