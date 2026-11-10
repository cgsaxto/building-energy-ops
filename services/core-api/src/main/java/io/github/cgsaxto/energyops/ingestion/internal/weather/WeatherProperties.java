package io.github.cgsaxto.energyops.ingestion.internal.weather;

import java.net.URI;
import java.time.LocalDate;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Weather import settings (ADR-0018).
 *
 * @param openMeteoModel pinned by evaluation/weather/RESULTS.md; change only together with an ADR addendum
 * @param since          earliest observation imported (the Met Éireann files go back 30 years)
 * @param recentDays     how far back the daily Open-Meteo import fills days Met Éireann hasn't published
 */
@Validated
@ConfigurationProperties("energyops.weather")
record WeatherProperties(
		@DefaultValue("https://clidata.met.ie/cli/climate_data/webdata/") @NotNull URI metEireannBaseUrl,
		@DefaultValue("https://historical-forecast-api.open-meteo.com/v1/forecast") @NotNull URI openMeteoUrl,
		@DefaultValue("ukmo_seamless") @NotBlank String openMeteoModel,
		@DefaultValue("2024-01-01") @NotNull LocalDate since,
		@DefaultValue("45") @Min(1) int recentDays,
		@DefaultValue("building-energy-ops/0.1") @NotBlank String userAgent) {
}
