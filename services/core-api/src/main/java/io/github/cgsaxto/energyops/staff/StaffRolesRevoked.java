package io.github.cgsaxto.energyops.staff;

import java.util.Set;

/**
 * A member's newer token no longer carries these platform roles, possibly their last (ADR-0022). Seen at the member's next token
 * after the identity provider revoked them, not at the moment of revocation.
 */
public record StaffRolesRevoked(String subject, String username, Set<String> roles) {

	public StaffRolesRevoked {
		roles = Set.copyOf(roles);
	}
}
