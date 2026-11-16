package io.github.cgsaxto.energyops.notification.internal;

import java.time.Duration;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param caseLink    link to a case, with {@code {reference}} replaced
 * @param quietPeriod a group is sent once its newest item is this old (one import's cases share an email)
 */
@Validated
@ConfigurationProperties("energyops.notification")
record NotificationProperties(@NotBlank String from, @NotBlank String caseLink, Duration sendInterval,
		Duration quietPeriod, @Min(1) int maxAttempts) {

	String linkTo(String reference) {
		return caseLink.replace("{reference}", reference);
	}
}
