package io.github.cgsaxto.energyops.buildings.internal;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.buildings.BuildingConfigChanged;
import io.github.cgsaxto.energyops.buildings.BuildingScope;
import io.github.cgsaxto.energyops.shared.error.ConflictException;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.id.Uuids;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * BLD-03: a building's tariffs form one timeline of periods {@code [validFrom, validTo)} without gaps between
 * them or overlaps. Adding a tariff from day D ends the period that covered D on D, and runs until the next
 * tariff's start (or open-ended). A period's rates can be corrected in place. Every change is audited.
 */
@Service
class TariffService {

	static final BigDecimal MAX_RATE_EUR = new BigDecimal("5");

	static final BigDecimal MAX_FACTOR_KG = new BigDecimal("2");

	record TariffPeriod(LocalDate validFrom, LocalDate validTo, BigDecimal dayRateEurPerKwh,
			BigDecimal nightRateEurPerKwh, BigDecimal emissionFactorKgPerKwh) {
	}

	private final JdbcClient jdbc;

	private final BuildingRepository buildings;

	private final ApplicationEventPublisher events;

	private final BigDecimal defaultEmissionFactor;

	private final Clock clock;

	TariffService(JdbcClient jdbc, BuildingRepository buildings, ApplicationEventPublisher events,
			@Value("${energyops.buildings.default-emission-factor-kg-kwh}") BigDecimal defaultEmissionFactor,
			Optional<Clock> clock) {
		this.jdbc = jdbc;
		this.buildings = buildings;
		this.events = events;
		this.defaultEmissionFactor = defaultEmissionFactor;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	List<TariffPeriod> list(String code, BuildingScope scope) {
		return periods(visible(code, scope).id());
	}

	/** A new period from {@code validFrom}; the emission factor defaults to the configured value. */
	@Transactional
	TariffPeriod add(String code, LocalDate validFrom, BigDecimal dayRate, BigDecimal nightRate,
			BigDecimal emissionFactor, String actor) {
		Building building = locked(code);
		BigDecimal factor = emissionFactor != null ? emissionFactor : defaultEmissionFactor;
		validate(validFrom, dayRate, nightRate, factor);
		List<TariffPeriod> existing = periods(building.id());
		if (existing.stream().anyMatch(p -> p.validFrom().equals(validFrom))) {
			throw new ConflictException("A tariff of " + code + " already starts on " + validFrom
					+ "; correct its rates instead");
		}
		LocalDate validTo = existing.stream().map(TariffPeriod::validFrom).filter(d -> d.isAfter(validFrom)).min(
				LocalDate::compareTo).orElse(null);
		// The period covering validFrom now ends there.
		jdbc.sql("""
				UPDATE tariff SET valid_to = ?
				WHERE building_id = ? AND valid_from < ? AND (valid_to IS NULL OR valid_to > ?)
				""").params(validFrom, building.id(), validFrom, validFrom).update();
		jdbc.sql("""
				INSERT INTO tariff (id, building_id, valid_from, valid_to, day_rate_eur_kwh, night_rate_eur_kwh,
				                    emission_factor_kg_kwh)
				VALUES (?, ?, ?, ?, ?, ?, ?)
				""").params(Uuids.v7(), building.id(), validFrom, validTo, dayRate, nightRate, factor).update();
		audit("TARIFF_ADDED", building, actor, validFrom, dayRate, nightRate, factor);
		return new TariffPeriod(validFrom, validTo, dayRate, nightRate, factor);
	}

	/** Corrects a period's rates; its dates stay. */
	@Transactional
	TariffPeriod correct(String code, LocalDate validFrom, BigDecimal dayRate, BigDecimal nightRate,
			BigDecimal emissionFactor, String actor) {
		Building building = locked(code);
		BigDecimal factor = emissionFactor != null ? emissionFactor : defaultEmissionFactor;
		validate(validFrom, dayRate, nightRate, factor);
		int rows = jdbc.sql("""
				UPDATE tariff SET day_rate_eur_kwh = ?, night_rate_eur_kwh = ?, emission_factor_kg_kwh = ?
				WHERE building_id = ? AND valid_from = ?
				""").params(dayRate, nightRate, factor, building.id(), validFrom).update();
		if (rows == 0) {
			throw new NotFoundException("No tariff of " + code + " starts on " + validFrom);
		}
		audit("TARIFF_CORRECTED", building, actor, validFrom, dayRate, nightRate, factor);
		return periods(building.id()).stream().filter(p -> p.validFrom().equals(validFrom)).findFirst().orElseThrow();
	}

	private List<TariffPeriod> periods(UUID buildingId) {
		return jdbc.sql("""
				SELECT valid_from, valid_to, day_rate_eur_kwh, night_rate_eur_kwh, emission_factor_kg_kwh FROM tariff
				WHERE building_id = ? ORDER BY valid_from
				""").param(buildingId)
			.query((rs, n) -> new TariffPeriod(rs.getObject("valid_from", LocalDate.class),
					rs.getObject("valid_to", LocalDate.class), rs.getBigDecimal("day_rate_eur_kwh"),
					rs.getBigDecimal("night_rate_eur_kwh"), rs.getBigDecimal("emission_factor_kg_kwh")))
			.list();
	}

	private static void validate(LocalDate validFrom, BigDecimal dayRate, BigDecimal nightRate, BigDecimal factor) {
		if (validFrom == null) {
			throw new IllegalArgumentException("validFrom is required");
		}
		for (BigDecimal rate : new BigDecimal[] { dayRate, nightRate }) {
			if (rate == null || rate.signum() < 0 || rate.compareTo(MAX_RATE_EUR) > 0) {
				throw new IllegalArgumentException("Rates are required, from 0 to " + MAX_RATE_EUR + " EUR/kWh");
			}
		}
		if (factor.signum() < 0 || factor.compareTo(MAX_FACTOR_KG) > 0) {
			throw new IllegalArgumentException("The emission factor is from 0 to " + MAX_FACTOR_KG + " kgCO2/kWh");
		}
	}

	/** The building, its row locked so concurrent tariff changes for it are serialised. */
	private Building locked(String code) {
		Building building = buildings.findByCode(code)
			.orElseThrow(() -> new NotFoundException("No building with code " + code));
		jdbc.sql("SELECT id FROM building WHERE id = ? FOR UPDATE").param(building.id()).query().singleRow();
		return building;
	}

	private Building visible(String code, BuildingScope scope) {
		Building building = buildings.findByCode(code)
			.orElseThrow(() -> new NotFoundException("No building with code " + code));
		if (!scope.includes(building.id())) {
			throw new AccessDeniedException("Not assigned to building " + code);
		}
		return building;
	}

	private void audit(String action, Building building, String actor, LocalDate validFrom, BigDecimal dayRate,
			BigDecimal nightRate, BigDecimal factor) {
		events.publishEvent(new BuildingConfigChanged(Uuids.v7(), action, building.id(), building.code(), actor,
				Map.of("validFrom", validFrom.toString(), "dayRateEurPerKwh", dayRate.toPlainString(),
						"nightRateEurPerKwh", nightRate.toPlainString(), "emissionFactorKgPerKwh",
						factor.toPlainString()),
				clock.instant()));
	}
}
