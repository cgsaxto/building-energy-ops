package io.github.cgsaxto.energyops.platform;

import io.micrometer.observation.ObservationPredicate;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Keeps health checks and Prometheus scrapes, which arrive every few seconds, out of the traces (NFR-05). Other
 * noise is switched off by name in application.yml ({@code management.observations.enable}).
 */
@Configuration(proxyBeanMethods = false)
class TracingConfiguration {

	@Bean
	ObservationPredicate noActuatorRequests() {
		return (name, context) -> !(context instanceof ServerRequestObservationContext request
				&& request.getCarrier() != null
				&& request.getCarrier().getRequestURI().startsWith("/actuator"));
	}
}
