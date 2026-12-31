package mx.quest.runway.twofactor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * One account's second factor, as stored. An account without an entry has none.
 *
 * @param principalId    the account
 * @param id             a random id of this enrolment: setting the second factor up again gives another, which ends what
 *                       was granted under the old one (a remembered browser)
 * @param secret         the app's secret as {@code ENC(…)}
 * @param recovery       the SHA-256 of each recovery code not used yet
 * @param enabledAt      when it was turned on (epoch milliseconds)
 * @param lastStep       the time step of the last accepted code; it and earlier ones are refused
 * @param wrong          wrong codes since the last right one
 * @param refusedUntil   until when codes are refused after too many wrong ones (epoch milliseconds; 0 = not refused)
 * @param browsers       the browsers that are not asked for a code for some days
 */
public record Enrolment(String principalId, String id, String secret, List<String> recovery, long enabledAt,
                        long lastStep, int wrong, long refusedUntil, List<Browser> browsers) {

    /** Browsers remembered per account; one more drops the oldest. */
    static final int MAX_BROWSERS = 20;

    /**
     * A browser that gave a code and is not asked again for some days.
     *
     * @param hash SHA-256 over the browser's random token, the console it is for and the account's password hash, so the
     *             entry means nothing on another console and nothing after a new password
     * @param at   when the code was given (epoch milliseconds); how long it counts is decided when it is used
     */
    public record Browser(String hash, long at) {
    }

    public Enrolment {
        Objects.requireNonNull(principalId, "principalId");
        id = id == null ? "" : id;
        secret = secret == null ? "" : secret;
        recovery = recovery == null ? List.of() : List.copyOf(recovery);
        browsers = browsers == null ? List.of() : List.copyOf(browsers);
    }

    Enrolment accepted(long step) {
        return new Enrolment(principalId, id, secret, recovery, enabledAt, step, 0, 0, browsers);
    }

    /** With the recovery code of this hash used up. The owner is in, so the count of wrong codes starts again. */
    Enrolment withoutRecovery(String hash) {
        return new Enrolment(principalId, id, secret, recovery.stream().filter(h -> !h.equals(hash)).toList(), enabledAt,
                lastStep, 0, 0, browsers);
    }

    Enrolment withRecovery(List<String> hashes) {
        return new Enrolment(principalId, id, secret, hashes, enabledAt, lastStep, wrong, refusedUntil, browsers);
    }

    Enrolment refused(int nowWrong, long until) {
        return new Enrolment(principalId, id, secret, recovery, enabledAt, lastStep, nowWrong, until, browsers);
    }

    Enrolment withBrowser(Browser browser) {
        List<Browser> all = new ArrayList<>(browsers);
        all.add(browser);
        return new Enrolment(principalId, id, secret, recovery, enabledAt, lastStep, wrong, refusedUntil,
                all.subList(Math.max(0, all.size() - MAX_BROWSERS), all.size()));
    }

    Enrolment withoutBrowsers() {
        return new Enrolment(principalId, id, secret, recovery, enabledAt, lastStep, wrong, refusedUntil, List.of());
    }

    /** Without the secret and the hashes, which must not reach a log. */
    @Override
    public String toString() {
        return "Enrolment[principalId=" + principalId + ", recovery=" + recovery.size() + ", wrong=" + wrong + "]";
    }
}
