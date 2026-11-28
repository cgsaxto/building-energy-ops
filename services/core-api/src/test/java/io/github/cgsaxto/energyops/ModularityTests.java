package io.github.cgsaxto.energyops;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Enforces the module boundaries from ADR-0003 on every build, and regenerates the module docs.
 */
class ModularityTests {

	private final ApplicationModules modules = ApplicationModules.of(CoreApiApplication.class);

	@Test
	void moduleBoundariesAreRespected() {
		modules.verify();
	}

	@Test
	void allPlannedModulesExist() {
		assertThat(modules.stream().map(module -> module.getIdentifier().toString()))
			.containsExactlyInAnyOrder("analysis", "audit", "buildings", "cases", "ingestion", "notification",
					"platform", "reports", "shared", "staff", "verification");
	}

	@Test
	void writeModuleDocumentation() {
		new Documenter(modules).writeDocumentation();
	}
}
