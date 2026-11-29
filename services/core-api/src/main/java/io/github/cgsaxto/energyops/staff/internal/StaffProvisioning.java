package io.github.cgsaxto.energyops.staff.internal;

import java.time.Clock;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.github.cgsaxto.energyops.staff.StaffDirectory.StaffMember;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Just-in-time provisioning (ADR-0022): a request from a human user, one whose token carries a platform realm
 * role, refreshes their staff row. A token that states its roles but has no platform role among them clears the
 * roles of someone already in the directory; it never adds anyone, so machine clients stay out. A token whose
 * roles claim is missing or malformed doesn't say which roles they have, and changes nothing. Tokens without
 * {@code iat}, which orders refreshes, are skipped. A failure is logged and never fails the request: the directory is best
 * effort, authorisation doesn't depend on it.
 */
@Configuration(proxyBeanMethods = false)
class StaffProvisioning implements WebMvcConfigurer, HandlerInterceptor {

	private static final Logger log = LoggerFactory.getLogger(StaffProvisioning.class);

	/** The platform's realm roles (ADR-0007); others an IdP adds by default (e.g. offline_access) are ignored. */
	static final Set<String> PLATFORM_ROLES = Set.of("ENERGY_MANAGER", "FACILITY_MANAGER", "VIEWER", "ADMIN");

	private final StaffService staff;

	private final Clock clock;

	StaffProvisioning(StaffService staff, Optional<Clock> clock) {
		this.staff = staff;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(this).addPathPatterns("/api/**");
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		if (SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken token
				&& token.isAuthenticated()) {
			Jwt jwt = token.getToken();
			try {
				refresh(jwt);
			}
			catch (RuntimeException e) {
				log.warn("Couldn't refresh staff member {}", jwt.getSubject(), e);
			}
		}
		return true;
	}

	private void refresh(Jwt jwt) {
		Optional<Set<String>> roles = platformRoles(jwt);
		if (roles.isEmpty() || jwt.getSubject() == null || jwt.getIssuedAt() == null) {
			return;
		}
		if (roles.get().isEmpty()) {
			staff.revokeAllRoles(jwt.getSubject(), tokenId(jwt), jwt.getIssuedAt(), clock.instant());
		}
		else {
			fromToken(jwt).ifPresent(
					member -> staff.provision(member, tokenId(jwt), jwt.getIssuedAt(), clock.instant()));
		}
	}

	/**
	 * The platform roles a token states, possibly none. Empty if {@code realm_access.roles} isn't there or isn't
	 * a list of strings: then the token doesn't say which roles the person has. Keycloak omits the claim for
	 * someone without any realm role, so accounts need one that isn't the platform's (ADR-0022).
	 */
	static Optional<Set<String>> platformRoles(Jwt jwt) {
		if (!(jwt.getClaims().get("realm_access") instanceof Map<?, ?> access)
				|| !(access.get("roles") instanceof Collection<?> roles)
				|| !roles.stream().allMatch(String.class::isInstance)) {
			return Optional.empty();
		}
		return Optional.of(roles.stream().map(String.class::cast).filter(PLATFORM_ROLES::contains)
			.collect(Collectors.toUnmodifiableSet()));
	}

	/** {@code jti} if present; otherwise issue time and subject, which also differ between tokens in practice. */
	static String tokenId(Jwt jwt) {
		return jwt.getId() != null ? jwt.getId() : jwt.getIssuedAt() + "/" + jwt.getSubject();
	}

	/** The member described by a token, if it is a human user's (a platform role and a username). */
	static Optional<StaffMember> fromToken(Jwt jwt) {
		Set<String> roles = platformRoles(jwt).orElse(Set.of());
		String username = jwt.getClaimAsString("preferred_username");
		if (roles.isEmpty() || username == null || jwt.getSubject() == null) {
			return Optional.empty();
		}
		return Optional.of(new StaffMember(jwt.getSubject(), username, jwt.getClaimAsString("name"),
				jwt.getClaimAsString("email"), roles));
	}
}
