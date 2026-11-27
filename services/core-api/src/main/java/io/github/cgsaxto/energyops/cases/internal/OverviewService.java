package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

import io.github.cgsaxto.energyops.analysis.ConsumptionQuery;
import io.github.cgsaxto.energyops.analysis.ConsumptionQuery.DailyConsumption;
import io.github.cgsaxto.energyops.buildings.BuildingAccess;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingSummary;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.SlaStatus;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import io.github.cgsaxto.energyops.verification.VerificationResults;
import io.github.cgsaxto.energyops.verification.VerificationResults.Summary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * The portfolio overview (UI-01), building-scoped like every query: consumption over a period, open cases by SLA
 * status, cases verified as recovered, and their annual savings with ESTIMATED and INDICATIVE kept apart (ADR-0014:
 * an indicative figure is never added to an estimated one).
 */
@Service
class OverviewService {

	static final int DEFAULT_DAYS = 30;

	static final int MAX_DAYS = 366;

	private final BuildingDirectory buildings;

	private final BuildingAccess access;

	private final ConsumptionQuery consumption;

	private final VerificationResults verifications;

	private final WorkingCalendar calendar;

	private final JdbcClient jdbc;

	private final Clock clock;

	OverviewService(BuildingDirectory buildings, BuildingAccess access, ConsumptionQuery consumption,
			VerificationResults verifications, WorkingCalendar calendar, JdbcClient jdbc, Optional<Clock> clock) {
		this.buildings = buildings;
		this.access = access;
		this.consumption = consumption;
		this.verifications = verifications;
		this.calendar = calendar;
		this.jdbc = jdbc;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	/**
	 * @param period        local days, both inclusive
	 * @param actualKwh     over the days with readings
	 * @param comparedDays  days with both an actual and an expected value: the only days {@code actualKwhCompared}
	 *                      and {@code expectedKwhCompared} sum, so the two are comparable
	 */
	record Consumption(BigDecimal actualKwh, int daysWithReadings, int completeDays, int comparedDays,
			BigDecimal actualKwhCompared, BigDecimal expectedKwhCompared) {
	}

	/** Cases still being handled or waiting for their verification: open, but not yet VERIFIED. */
	record OpenCases(int total, Map<SlaStatus, Integer> bySla, Map<String, Integer> bySeverity) {
	}

	/** Annual figures of the verified cases whose savings have this status; money and CO2 only with a tariff. */
	record SavingsGroup(int cases, BigDecimal annualKwh, BigDecimal annualEur, BigDecimal annualKgCo2) {
	}

	record Savings(SavingsGroup estimated, SavingsGroup indicative) {
	}

	/** @param verifiedCases cases whose latest verification found the building RECOVERED (VERIFIED or CLOSED) */
	record BuildingOverview(String code, String name, Consumption consumption, OpenCases openCases, int verifiedCases,
			Savings savings) {
	}

	/** @param to defaults to the latest day with readings in any visible building, so a demo isn't empty */
	record Overview(LocalDate from, LocalDate to, BuildingOverview totals, List<BuildingOverview> buildings) {
	}

	private record CaseRow(UUID id, UUID buildingId, CaseState state, String severity, LocalDate acknowledgeBy,
			LocalDate resolveBy, boolean unverified) {
	}

	Overview overview(Authentication caller, LocalDate from, LocalDate to) {
		List<BuildingSummary> visible = buildings.visible(access.scopeOf(caller));
		LocalDate today = DublinTime.localDate(clock.instant());
		LocalDate end = to != null ? to
				: visible.stream().map(b -> consumption.lastDayWithReadings(b.id())).flatMap(Optional::stream)
					.max(LocalDate::compareTo).orElse(today.minusDays(1));
		LocalDate start = from != null ? from : end.minusDays(DEFAULT_DAYS - 1);
		if (start.isAfter(end) || start.plusDays(MAX_DAYS).isBefore(end)) {
			throw new IllegalArgumentException("from must be on or before to, at most " + MAX_DAYS + " days apart");
		}
		List<CaseRow> cases = cases(visible.stream().map(BuildingSummary::id).toList());
		Map<UUID, Summary> latest = verifications.latestCompleted(cases.stream()
			.filter(c -> c.state() == CaseState.VERIFIED || c.state() == CaseState.CLOSED && !c.unverified())
			.map(CaseRow::id).toList());
		OrganisationCalendar organisation = calendar.current();
		List<BuildingOverview> rows = new ArrayList<>();
		for (BuildingSummary b : visible) {
			List<CaseRow> mine = cases.stream().filter(c -> c.buildingId().equals(b.id())).toList();
			rows.add(new BuildingOverview(b.code(), b.name(), consumption(b.id(), start, end),
					open(mine, today, organisation), verified(mine, latest).size(), savings(verified(mine, latest))));
		}
		return new Overview(start, end, total(rows), rows);
	}

	private Consumption consumption(UUID building, LocalDate from, LocalDate to) {
		BigDecimal actual = BigDecimal.ZERO;
		BigDecimal actualCompared = BigDecimal.ZERO;
		BigDecimal expectedCompared = BigDecimal.ZERO;
		int withReadings = 0;
		int complete = 0;
		int compared = 0;
		for (DailyConsumption d : consumption.daily(building, from, to)) {
			if (d.actualKwh() == null) {
				continue;
			}
			actual = actual.add(d.actualKwh());
			withReadings++;
			complete += d.complete() ? 1 : 0;
			if (d.expectedKwh() != null) {
				actualCompared = actualCompared.add(d.actualKwh());
				expectedCompared = expectedCompared.add(d.expectedKwh());
				compared++;
			}
		}
		return new Consumption(actual, withReadings, complete, compared, actualCompared, expectedCompared);
	}

	private static OpenCases open(List<CaseRow> cases, LocalDate today, OrganisationCalendar calendar) {
		Map<SlaStatus, Integer> bySla = new EnumMap<>(SlaStatus.class);
		Map<String, Integer> bySeverity = new TreeMap<>();
		int total = 0;
		for (CaseRow c : cases) {
			if (!c.state().isOpen() || c.state() == CaseState.VERIFIED) {
				continue; // a verified case only awaits the energy manager's close: it counts as verified
			}
			total++;
			bySla.merge(SlaStatus.of(c.state(), c.acknowledgeBy(), c.resolveBy(), today, calendar), 1, Integer::sum);
			bySeverity.merge(c.severity(), 1, Integer::sum);
		}
		return new OpenCases(total, bySla, bySeverity);
	}

	private static List<Summary> verified(List<CaseRow> cases, Map<UUID, Summary> latest) {
		return cases.stream().map(c -> latest.get(c.id()))
			.filter(s -> s != null && "RECOVERED".equals(s.recoveryOutcome())).toList();
	}

	private static Savings savings(Collection<Summary> verified) {
		return new Savings(group(verified, "ESTIMATED"), group(verified, "INDICATIVE"));
	}

	private static SavingsGroup group(Collection<Summary> verified, String status) {
		List<Summary> these = verified.stream().filter(s -> status.equals(s.savingsStatus())).toList();
		return new SavingsGroup(these.size(), sum(these, Summary::annualKwh), sum(these, Summary::annualEur),
				sum(these, Summary::annualKgCo2));
	}

	private static BigDecimal sum(Collection<Summary> rows, Function<Summary, BigDecimal> field) {
		return rows.stream().map(field).filter(v -> v != null).reduce(BigDecimal.ZERO, BigDecimal::add);
	}

	private static BuildingOverview total(List<BuildingOverview> rows) {
		Map<SlaStatus, Integer> bySla = new EnumMap<>(SlaStatus.class);
		Map<String, Integer> bySeverity = new TreeMap<>();
		rows.forEach(r -> {
			r.openCases().bySla().forEach((k, v) -> bySla.merge(k, v, Integer::sum));
			r.openCases().bySeverity().forEach((k, v) -> bySeverity.merge(k, v, Integer::sum));
		});
		Function<Function<BuildingOverview, BigDecimal>, BigDecimal> add = f -> rows.stream().map(f)
			.reduce(BigDecimal.ZERO, BigDecimal::add);
		return new BuildingOverview(null, null,
				new Consumption(add.apply(r -> r.consumption().actualKwh()),
						rows.stream().mapToInt(r -> r.consumption().daysWithReadings()).sum(),
						rows.stream().mapToInt(r -> r.consumption().completeDays()).sum(),
						rows.stream().mapToInt(r -> r.consumption().comparedDays()).sum(),
						add.apply(r -> r.consumption().actualKwhCompared()),
						add.apply(r -> r.consumption().expectedKwhCompared())),
				new OpenCases(rows.stream().mapToInt(r -> r.openCases().total()).sum(), bySla, bySeverity),
				rows.stream().mapToInt(BuildingOverview::verifiedCases).sum(),
				new Savings(totalGroup(rows, Savings::estimated), totalGroup(rows, Savings::indicative)));
	}

	private static SavingsGroup totalGroup(List<BuildingOverview> rows, Function<Savings, SavingsGroup> which) {
		List<SavingsGroup> groups = rows.stream().map(r -> which.apply(r.savings())).toList();
		return new SavingsGroup(groups.stream().mapToInt(SavingsGroup::cases).sum(),
				groups.stream().map(SavingsGroup::annualKwh).reduce(BigDecimal.ZERO, BigDecimal::add),
				groups.stream().map(SavingsGroup::annualEur).reduce(BigDecimal.ZERO, BigDecimal::add),
				groups.stream().map(SavingsGroup::annualKgCo2).reduce(BigDecimal.ZERO, BigDecimal::add));
	}

	private List<CaseRow> cases(List<UUID> buildingIds) {
		if (buildingIds.isEmpty()) {
			return List.of();
		}
		return jdbc.sql("""
				SELECT id, building_id, state, severity, ack_due_on, resolve_due_on, unverified FROM anomaly_case
				WHERE building_id = ANY(?)
				""").param(buildingIds.toArray(UUID[]::new))
			.query((rs, n) -> new CaseRow(rs.getObject("id", UUID.class), rs.getObject("building_id", UUID.class),
					CaseState.valueOf(rs.getString("state")), rs.getString("severity"),
					rs.getObject("ack_due_on", LocalDate.class), rs.getObject("resolve_due_on", LocalDate.class),
					rs.getBoolean("unverified")))
			.list();
	}
}
