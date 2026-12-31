package mx.quest.runway.security;

import java.util.Locale;
import mx.quest.runway.console.OperatorMessageSource;
import mx.quest.runway.mail.PlatformMailer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Tells an account's owner by mail about something only they can judge: codes being guessed after a right password, a
 * second factor turned on or off, a sign-in provider linked. Best effort, and never in the request's way: without platform
 * mail or a recovery address nothing is sent, and the journal has the event either way. A notice holds no secret and no
 * link.
 */
@Component
public class SignInNotices {

    private static final Logger log = LoggerFactory.getLogger(SignInNotices.class);

    /** What happened; the message keys are {@code notice.<key>.subject} and {@code .body}. */
    public enum Kind {
        GUESSING("guessing"), TURNED_ON("twoFactorOn"), TURNED_OFF("twoFactorOff"),
        PROVIDER_LINKED("providerLinked");

        private final String key;

        Kind(String key) {
            this.key = key;
        }
    }

    private final PlatformMailer mailer;
    private final OperatorMessageSource messages;

    public SignInNotices(PlatformMailer mailer, OperatorMessageSource messages) {
        this.mailer = mailer;
        this.messages = messages;
    }

    /** @param where the console it is about: a site's name, or the platform's */
    public void tell(User user, Kind kind, String where, Locale locale) {
        if (user.recoveryEmail().isBlank() || !mailer.isConfigured()) {
            return;
        }
        Object[] facts = {user.username(), where};
        String subject = messages.getMessage("notice." + kind.key + ".subject", facts, locale);
        String body = messages.getMessage("notice." + kind.key + ".body", facts, locale);
        Thread.ofVirtual().name("sign-in-notice").start(() -> {
            try {
                mailer.send(user.recoveryEmail(), subject, body);
            } catch (Exception failed) {
                log.warn("the notice '{}' to account '{}' could not be sent: {}", kind, user.username(), failed.toString());
            }
        });
    }
}
