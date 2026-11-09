package io.github.cgsaxto.energyops.platform.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

/**
 * Maps a Keycloak access token to Spring Security authorities.
 *
 * <ul>
 *   <li>realm roles ({@code realm_access.roles}) become {@code ROLE_<name>}, e.g. {@code ROLE_FACILITY_MANAGER};</li>
 *   <li>OAuth2 scopes ({@code scope}) become {@code SCOPE_<name>}, e.g. {@code SCOPE_readings:write}.</li>
 * </ul>
 *
 * The principal name is the token subject ({@code sub}): stable even if a username changes.
 */
public final class KeycloakJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

	static final String ROLE_PREFIX = "ROLE_";

	private final JwtGrantedAuthoritiesConverter scopes = new JwtGrantedAuthoritiesConverter();

	@Override
	public AbstractAuthenticationToken convert(Jwt jwt) {
		Collection<GrantedAuthority> authorities = Stream
			.concat(realmRoles(jwt), scopes.convert(jwt).stream())
			.toList();
		return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
	}

	private static Stream<GrantedAuthority> realmRoles(Jwt jwt) {
		Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
		if (realmAccess == null || !(realmAccess.get("roles") instanceof List<?> roles)) {
			return Stream.empty();
		}
		return roles.stream()
			.filter(String.class::isInstance)
			.map(role -> new SimpleGrantedAuthority(ROLE_PREFIX + role));
	}
}
