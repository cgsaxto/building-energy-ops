package io.github.cgsaxto.energyops.platform;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * Spring Modulith's {@code @ApplicationModuleListener} runs asynchronously after the publishing transaction
 * commits; that needs {@code @Async} support. Boot's task executor uses virtual threads
 * ({@code spring.threads.virtual.enabled}).
 */
@Configuration(proxyBeanMethods = false)
@EnableAsync
class AsyncConfiguration {
}
