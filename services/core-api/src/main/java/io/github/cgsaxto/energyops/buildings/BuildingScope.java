package io.github.cgsaxto.energyops.buildings;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * The buildings a caller may see (ADR-0007). Every query for building-owned data takes one, so scoping can't be
 * forgotten: resolve it with {@link BuildingAccess#scopeOf}.
 *
 * @param unrestricted all buildings (energy managers, viewers)
 * @param buildingIds  otherwise, the buildings the caller is assigned to (facility managers)
 */
public record BuildingScope(boolean unrestricted, Set<UUID> buildingIds) {

	public static final BuildingScope ALL = new BuildingScope(true, Set.of());

	public static final BuildingScope NONE = new BuildingScope(false, Set.of());

	public BuildingScope {
		buildingIds = Set.copyOf(buildingIds);
	}

	public static BuildingScope only(Collection<UUID> buildingIds) {
		return new BuildingScope(false, Set.copyOf(buildingIds));
	}

	public boolean includes(UUID buildingId) {
		return unrestricted || buildingIds.contains(buildingId);
	}
}
