package io.github.cgsaxto.energyops.platform;

/**
 * A module's gauges whose values come from the database or another service (NFR-05): refreshed on a schedule
 * rather than at scrape time, so a scrape never waits on a query. Tests call {@link #refresh()} directly.
 */
public interface MetricsRefresher {

	void refresh();
}
