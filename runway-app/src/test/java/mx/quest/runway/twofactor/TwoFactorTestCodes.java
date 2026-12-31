package mx.quest.runway.twofactor;

import java.util.List;

/** What the tests of other packages need of an authenticator app. */
public final class TwoFactorTestCodes {

    private TwoFactorTestCodes() {
    }

    public static String newSecret() {
        return Totp.newSecret();
    }

    /** The code the app shows now. */
    public static String current(String secret) {
        return Totp.code(secret, Totp.stepAt(System.currentTimeMillis()));
    }

    /** Six digits that are no code of {@code secret} now or in the next minutes. */
    public static String wrong(String secret) {
        long step = Totp.stepAt(System.currentTimeMillis());
        List<String> right = java.util.stream.LongStream.rangeClosed(step - 2, step + 10)
                .mapToObj(s -> Totp.code(secret, s)).toList();
        int candidate = 0;
        while (right.contains("%06d".formatted(candidate))) {
            candidate++;
        }
        return "%06d".formatted(candidate);
    }

    /** Lets the current code be used although the test just used it, so that no test waits half a minute. */
    public static void forgetUsedCodes(TwoFactorStore store, AccountRef account) {
        store.update(account, e -> new Enrolment(e.principalId(), e.id(), e.secret(), e.recovery(), e.enabledAt(), 0,
                e.wrong(), e.refusedUntil(), e.browsers()));
    }
}
