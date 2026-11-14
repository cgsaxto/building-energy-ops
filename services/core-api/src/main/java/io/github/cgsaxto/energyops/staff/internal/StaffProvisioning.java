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
 * role, refreshes their staff row. Machine clients have none and are skipped, as are tokens without
 * {@code iat}, which orders refreshes. A failure is logged and never fails the request: the directory is best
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
		if (SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken token) {
			Jwt jwt = token.getToken();
			fromToken(jwt).filter(member -> jwt.getIssuedAt() != null).ifPresent(member -> {
				try {
					staff.provision(member, tokenId(jwt), jwt.getIssuedAt(), clock.instant());
				}
				catch (RuntimeException e) {
					log.warn("Couldn't refresh staff member {}", member.username(), e);
				}
			});
		}
		return true;
	}

	/** {@code jti} if present; otherwise issue time and subject, which also differ between tokens in practice. */
	static String tokenId(Jwt jwt) {
		return jwt.getId() != null ? jwt.getId() : jwt.getIssuedAt() + "/" + jwt.getSubject();
	}

	/** The member described by a token, if it is a human user's (a platform role and a username). */
	static Optional<StaffMember> fromToken(Jwt jwt) {
		Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
		Set<String> roles = realmAccess == null || !(realmAccess.get("roles") instanceof Collection<?> list) ? Set.of()
				: list.stream().map(String::valueOf).filter(PLATFORM_ROLES::contains).collect(Collectors.toSet());
		String username = jwt.getClaimAsString("preferred_username");
		if (roles.isEmpty() || username == null || jwt.getSubject() == null) {
			return Optional.empty();
		}
		return Optional.of(new StaffMember(jwt.getSubject(), username, jwt.getClaimAsString("name"),
				jwt.getClaimAsString("email"), roles));
	}
}
