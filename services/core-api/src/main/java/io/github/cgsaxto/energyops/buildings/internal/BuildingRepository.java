package io.github.cgsaxto.energyops.buildings.internal;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface BuildingRepository extends JpaRepository<Building, UUID> {

	Optional<Building> findByCode(String code);

	boolean existsByCode(String code);

	List<Building> findAllByOrderByCode();
}
