package mx.quest.demo;

import java.util.List;

/**
 * The on-disk shape of {@code member.yml}: the site's one demo member, an account that exists only to show
 * {@link mx.quest.runway.spi.service.OneTimeCodes}.
 *
 * @param sealedSecret what {@code begin} handed out: encrypted, and of use to this plugin only
 * @param active       whether a first code was given; until then the setup can still be shown
 * @param lastStep     the step of the last accepted code, so that no code works twice
 * @param wrong        wrong codes since the last right one
 * @param recovery     the hash of each recovery code not used yet
 */
public record DemoMember(String sealedSecret, boolean active, long lastStep, int wrong, List<String> recovery) {

    public DemoMember {
        recovery = recovery == null ? List.of() : List.copyOf(recovery);
    }

    /** Without the secret and the hashes: a log line must not carry them. */
    @Override
    public String toString() {
        return "DemoMember[active=" + active + ", wrong=" + wrong + "]";
    }
}
