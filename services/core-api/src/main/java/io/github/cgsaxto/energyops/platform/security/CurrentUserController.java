package io.github.cgsaxto.energyops.platform.security;

import java.util.Set;
import java.util.TreeSet;

import io.swagger.v3.oas.annotations.Operation;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Who am I? Used by the console to adapt the UI, and by smoke tests to prove the token round trip.
 */
@RestController
@RequestMapping("/api/v1/me")
class CurrentUserController {

	@GetMapping
	@Operation(summary = "Identity, roles and scopes of the caller")
	CurrentUser me(JwtAuthenticationToken authentication) {
		Set<String> roles = new TreeSet<>();
		Set<String> scopes = new TreeSet<>();
		for (GrantedAuthority authority : authentication.getAuthorities()) {
			String name = authority.getAuthority();
			if (name.startsWith(KeycloakJwtAuthenticationConverter.ROLE_PREFIX)) {
				roles.add(name.substring(KeycloakJwtAuthenticationConverter.ROLE_PREFIX.length()));
			}
			else if (name.startsWith("SCOPE_")) {
				scopes.add(name.substring("SCOPE_".length()));
			}
		}
		return new CurrentUser(authentication.getName(),
				authentication.getToken().getClaimAsString("preferred_username"), roles, scopes);
	}

	record CurrentUser(String subject, String username, Set<String> roles, Set<String> scopes) {
	}
}
