package io.github.cgsaxto.energyops.buildings;

import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;

/**
 * Published API: the organisation working calendar as configured now (BLD-05, ADR-0010): weekends, Irish public
 * holidays and the organisation's own non-working days. Used for SLAs, for deciding which imported days need
 * detection, for extracts and for the consumption API. Take one per operation, so it sees one consistent calendar.
 */
public interface WorkingCalendar {

	OrganisationCalendar current();
}
