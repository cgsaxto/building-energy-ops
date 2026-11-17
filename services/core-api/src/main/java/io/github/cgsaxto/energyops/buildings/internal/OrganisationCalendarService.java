package io.github.cgsaxto.energyops.buildings.internal;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import io.github.cgsaxto.energyops.buildings.OrganisationCalendarChanged;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.id.Uuids;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * BLD-05. A change applies from then on: SLA dates already set and analyses already run aren't recomputed, so a
 * shutdown should be entered before it starts (docs/case-lifecycle.md).
 */
@Service
class OrganisationCalendarService implements WorkingCalendar {

	record NonWorkingDay(LocalDate day, String note) {
	}

	private final JdbcClient jdbc;

	private final ApplicationEventPublisher events;

	private final Clock clock;

	OrganisationCalendarService(JdbcClient jdbc, ApplicationEventPublisher events, Optional<Clock> clock) {
		this.jdbc = jdbc;
		this.events = events;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@Override
	public OrganisationCalendar current() {
		return OrganisationCalendar.irishWith(
				jdbc.sql("SELECT day FROM organisation_non_working_day").query(LocalDate.class).list());
	}

	List<NonWorkingDay> list(LocalDate from, LocalDate to) {
		return jdbc.sql("SELECT day, note FROM organisation_non_working_day WHERE day BETWEEN ? AND ? ORDER BY day")
			.params(from, to).query((rs, n) -> new NonWorkingDay(rs.getObject("day", LocalDate.class),
					rs.getString("note")))
			.list();
	}

	/** Adds the day, or changes its note. */
	@Transactional
	NonWorkingDay put(LocalDate day, String note, String actor) {
		if (note == null || note.isBlank() || note.length() > 200) {
			throw new IllegalArgumentException("A note of 1 to 200 characters is required");
		}
		jdbc.sql("""
				INSERT INTO organisation_non_working_day (day, note, created_by, created_at) VALUES (?, ?, ?, ?)
				ON CONFLICT (day) DO UPDATE SET note = EXCLUDED.note
				""").params(day, note.strip(), actor, clock.instant().atOffset(ZoneOffset.UTC)).update();
		events.publishEvent(new OrganisationCalendarChanged(Uuids.v7(), "NON_WORKING_DAY_SET", day, note.strip(),
				actor, clock.instant()));
		return new NonWorkingDay(day, note.strip());
	}

	@Transactional
	void remove(LocalDate day, String actor) {
		if (jdbc.sql("DELETE FROM organisation_non_working_day WHERE day = ?").param(day).update() == 0) {
			throw new NotFoundException("No organisation non-working day " + day);
		}
		events.publishEvent(new OrganisationCalendarChanged(Uuids.v7(), "NON_WORKING_DAY_REMOVED", day, null, actor,
				clock.instant()));
	}
}
