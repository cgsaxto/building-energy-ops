package io.github.cgsaxto.energyops.buildings;

import org.springframework.security.core.Authentication;

/** Published API of the buildings module: which buildings a caller may see (ADR-0007). */
public interface BuildingAccess {

	/**
	 * Energy managers, viewers and admins see every building; facility managers the buildings they are assigned
	 * to; anyone else (e.g. the ingestion client) none.
	 */
	BuildingScope scopeOf(Authentication caller);
}
