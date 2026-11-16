package io.github.cgsaxto.energyops.notification.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.cgsaxto.energyops.notification.internal.Mails.Mail;
import io.github.cgsaxto.energyops.notification.internal.NotificationStore.Group;
import io.github.cgsaxto.energyops.notification.internal.NotificationStore.Row;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends pending notifications, one email per recipient and group, once the group's newest item is older than the
 * quiet period. At least once: an email whose status update is lost is sent again. A failure is retried on the
 * next run, until the maximum attempts.
 */
@Service
@EnableConfigurationProperties(NotificationProperties.class)
class NotificationSender {

	private static final Logger log = LoggerFactory.getLogger(NotificationSender.class);

	static final int GROUPS_PER_RUN = 50;

	private final NotificationStore store;

	private final JavaMailSender mail;

	private final NotificationProperties properties;

	private final TransactionTemplate tx;

	NotificationSender(NotificationStore store, JavaMailSender mail, NotificationProperties properties,
			TransactionTemplate tx) {
		this.store = store;
		this.mail = mail;
		this.properties = properties;
		this.tx = tx;
	}

	/** @return emails sent */
	int sendReady(Instant now) {
		int sent = 0;
		for (Group group : store.ready(now.minus(properties.quietPeriod()), GROUPS_PER_RUN)) {
			if (Boolean.TRUE.equals(tx.execute(status -> send(group, now)))) {
				sent++;
			}
		}
		return sent;
	}

	private boolean send(Group group, Instant now) {
		List<Row> rows = store.lock(group);
		if (rows.isEmpty()) {
			return false; // another instance is on it
		}
		Mail m = Mails.render(rows, rows.getFirst().payload().get("name").asString(), properties);
		try {
			SimpleMailMessage message = new SimpleMailMessage();
			message.setFrom(properties.from());
			message.setTo(m.to());
			message.setSubject(m.subject());
			message.setText(m.body());
			mail.send(message);
		}
		catch (MailException e) {
			log.warn("Couldn't send '{}' to {}: {}", m.subject(), m.to(), e.getMessage());
			store.failed(rows, e.getMessage(), properties.maxAttempts());
			return false;
		}
		store.sent(rows, now);
		return true;
	}

	/** Its own clock: the sender is called through its bean, which may be proxied. */
	@Component
	@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
	static class Schedule {

		private final NotificationSender sender;

		private final Clock clock;

		Schedule(NotificationSender sender, Optional<Clock> clock) {
			this.sender = sender;
			this.clock = clock.orElse(Clock.systemUTC());
		}

		@Scheduled(fixedDelayString = "${energyops.notification.send-interval}")
		@SchedulerLock(name = "notification-sender", lockAtMostFor = "PT5M")
		void run() {
			sender.sendReady(clock.instant());
		}
	}
}
