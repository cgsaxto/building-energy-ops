package io.github.cgsaxto.energyops.cases.domain;

/**
 * Who acts on a case, in the capacities the transition rules ask about. An energy manager who is also the
 * assignee (e.g. of a {@code DATA_QUALITY} case) has both.
 *
 * @param subject null for the system
 */
public record Actor(String subject, boolean system, boolean energyManager, boolean assignee) {

	public static final Actor SYSTEM = new Actor(null, true, false, false);

	public static Actor user(String subject, boolean energyManager, boolean assignee) {
		return new Actor(subject, false, energyManager, assignee);
	}
}
