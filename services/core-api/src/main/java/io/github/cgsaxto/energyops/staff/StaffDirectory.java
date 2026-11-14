package io.github.cgsaxto.energyops.staff;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Published API of the staff module (ADR-0022). */
public interface StaffDirectory {

	Optional<StaffMember> bySubject(String subject);

	Optional<StaffMember> byUsername(String username);

	/** Members holding the realm role, by username. */
	List<StaffMember> withRole(String role);

	/**
	 * @param subject     the identity provider's {@code sub}
	 * @param displayName may be null if the provider sent no name
	 * @param email       may be null if the provider sent no address
	 * @param roles       realm roles from the member's latest token
	 */
	record StaffMember(String subject, String username, String displayName, String email, Set<String> roles) {

		public StaffMember {
			roles = Set.copyOf(roles);
		}

		public boolean hasRole(String role) {
			return roles.contains(role);
		}
	}
}
