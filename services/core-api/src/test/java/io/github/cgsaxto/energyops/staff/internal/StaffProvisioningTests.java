package io.github.cgsaxto.energyops.staff.internal;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.staff.StaffDirectory.StaffMember;

import org.springframework.security.oauth2.jwt.Jwt;

import static org.assertj.core.api.Assertions.assertThat;

class StaffProvisioningTests {

	@Test
	void humanTokenBecomesAMemberWithOnlyPlatformRoles() {
		Jwt jwt = token("sub-1", Map.of("preferred_username", "fm.cork", "name", "Aoife Demo", "email",
				"fm.cork@brightwater.example", "realm_access",
				Map.of("roles", List.of("FACILITY_MANAGER", "offline_access", "default-roles-energyops"))));

		StaffMember member = StaffProvisioning.fromToken(jwt).orElseThrow();

		assertThat(member.subject()).isEqualTo("sub-1");
		assertThat(member.username()).isEqualTo("fm.cork");
		assertThat(member.displayName()).isEqualTo("Aoife Demo");
		assertThat(member.email()).isEqualTo("fm.cork@brightwater.example");
		assertThat(member.roles()).containsExactly("FACILITY_MANAGER");
	}

	@Test
	void machineClientsAndTokensWithoutAPlatformRoleAreSkipped() {
		assertThat(StaffProvisioning.fromToken(token("svc", Map.of("azp", "meter-ingestion")))).isEmpty();
		assertThat(StaffProvisioning.fromToken(token("svc", Map.of("preferred_username", "service-account-x",
				"realm_access", Map.of("roles", List.of("offline_access")))))).isEmpty();
	}

	@Test
	void aTokenStatesItsPlatformRolesOrNoneOrDoesntSay() {
		assertThat(StaffProvisioning.platformRoles(roles(List.of("VIEWER", "STAFF")))).contains(Set.of("VIEWER"));
		assertThat(StaffProvisioning.platformRoles(roles(List.of("STAFF")))).contains(Set.of());
		assertThat(StaffProvisioning.platformRoles(roles(List.of()))).contains(Set.of());

		assertThat(StaffProvisioning.platformRoles(token("s", Map.of("azp", "x")))).isEmpty();
		assertThat(StaffProvisioning.platformRoles(roles("VIEWER"))).isEmpty();
		assertThat(StaffProvisioning.platformRoles(roles(List.of("STAFF", 42)))).isEmpty();
		assertThat(StaffProvisioning.platformRoles(roles(Arrays.asList("VIEWER", null)))).isEmpty();
	}

	private static Jwt roles(Object roles) {
		return token("s", Map.of("realm_access", Map.of("roles", roles)));
	}

	@Test
	void nameAndEmailAreOptional() {
		StaffMember member = StaffProvisioning.fromToken(token("sub-2", Map.of("preferred_username", "viewer",
				"realm_access", Map.of("roles", List.of("VIEWER"))))).orElseThrow();

		assertThat(member.displayName()).isNull();
		assertThat(member.email()).isNull();
	}

	private static Jwt token(String subject, Map<String, Object> claims) {
		return Jwt.withTokenValue("t").header("alg", "none").subject(subject).claims(c -> c.putAll(claims)).build();
	}
}
