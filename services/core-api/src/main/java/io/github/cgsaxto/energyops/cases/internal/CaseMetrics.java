package io.github.cgsaxto.energyops.cases.internal;

import java.time.Clock;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.SlaStatus;
import io.github.cgsaxto.energyops.platform.MetricsRefresher;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Open cases by SLA status (NFR-05), counted as the overview counts them: a VERIFIED case only awaits the energy
 * manager's close and isn't open. Every status is reported, at zero too.
 */
@Component
class CaseMetrics implements MetricsRefresher {

	private final JdbcClient jdbc;

	private final WorkingCalendar calendar;

	private final Clock clock;

	private final Map<SlaStatus, AtomicLong> open = new EnumMap<>(SlaStatus.class);

	CaseMetrics(MeterRegistry registry, JdbcClient jdbc, WorkingCalendar calendar, Optional<Clock> clock) {
		this.jdbc = jdbc;
		this.calendar = calendar;
		this.clock = clock.orElse(Clock.systemUTC());
		for (SlaStatus status : SlaStatus.values()) {
			AtomicLong count = new AtomicLong();
			open.put(status, count);
			Gauge.builder("energyops.cases.open", count, AtomicLong::get)
				.description("Open cases by where they stand against their SLA (NONE: fixed, being verified)")
				.tag("sla_status", status.name())
				.register(registry);
		}
	}

	@Override
	public void refresh() {
		LocalDate today = DublinTime.localDate(clock.instant());
		OrganisationCalendar organisation = calendar.current();
		Map<SlaStatus, Long> counts = new EnumMap<>(SlaStatus.class);
		jdbc.sql("""
				SELECT state, ack_due_on, resolve_due_on FROM anomaly_case
				WHERE state NOT IN ('VERIFIED', 'CLOSED', 'DISMISSED')
				""")
			.query((rs, n) -> SlaStatus.of(CaseState.valueOf(rs.getString("state")),
					rs.getObject("ack_due_on", LocalDate.class), rs.getObject("resolve_due_on", LocalDate.class), today,
					organisation))
			.list()
			.forEach(status -> counts.merge(status, 1L, Long::sum));
		open.forEach((status, count) -> count.set(counts.getOrDefault(status, 0L)));
	}
}
