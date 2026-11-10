package io.github.cgsaxto.energyops.ingestion;

import java.time.Instant;

/**
 * Effective hourly temperatures of a station changed between {@code from} and {@code to} (inclusive),
 * typically when Met Éireann's monthly release replaces Open-Meteo values. Verifications that used any of
 * these hours, in any window, become stale (ADR-0018).
 */
public record WeatherRevised(String stationId, Instant from, Instant to, int hoursChanged) {
}
