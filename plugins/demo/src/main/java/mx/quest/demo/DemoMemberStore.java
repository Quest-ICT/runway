package mx.quest.demo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import mx.quest.runway.spi.model.CodeSetup;
import mx.quest.runway.spi.service.OneTimeCodes;
import mx.quest.runway.spi.service.PluginSiteFiles;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * A second factor for an account the <b>plugin</b> keeps, with the kernel's {@link OneTimeCodes}: one demo member per
 * site, in {@value #FILE}. A real plugin has many members and a password in front; what matters here is what the service
 * leaves to the plugin, and this class does all of it:
 *
 * <ul>
 *   <li><b>limit wrong codes</b>: after {@value #MAX_WRONG} in a row no code is accepted, a recovery code is. The service
 *       cannot do it, since it does not know the plugin's accounts;</li>
 *   <li><b>use a code once</b>: the step of the last accepted code is stored, under a lock, before the answer;
 *       <b>the lock covers this server only</b>. On a cluster two nodes could each accept the same code, or each count their own
 *       wrong ones, so a plugin meant for one keeps its accounts where every node sees one lock: a database row, or a lock
 *       file in the shared folder;</li>
 *   <li><b>activate only after a first code</b>, which proves that the app has the secret;</li>
 *   <li><b>tell "cannot be read" from "wrong"</b>: on a server with another key no code can be right, and counting those
 *       would lock every member out.</li>
 * </ul>
 *
 * <p>{@value #FILE} is declared personal in {@code plugin.yml}, so a transfer copy leaves it out.
 */
public class DemoMemberStore {

    static final String FILE = "member.yml";
    static final int MAX_WRONG = 5;

    /** What became of a code. */
    public enum Answer { ACCEPTED, RECOVERY_USED, WRONG, REFUSED, UNREADABLE, NO_MEMBER }

    /** An answer, and the recovery codes to show once when the first code activated the member. */
    public record Checked(Answer answer, List<String> recoveryCodes) {
    }

    private final PluginSiteFiles files;
    private final OneTimeCodes codes;
    private final YAMLMapper yaml = YAMLMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private final ConcurrentMap<String, Object> locks = new ConcurrentHashMap<>();

    public DemoMemberStore(PluginSiteFiles files, OneTimeCodes codes) {
        this.files = files;
        this.codes = codes;
    }

    /** Whether secrets can be sealed on this server at all. */
    public boolean available() {
        return codes.available();
    }

    public Optional<DemoMember> member(String siteId) {
        try {
            Optional<String> text = files.readText(siteId, FILE);
            return text.isEmpty() || text.get().isBlank() ? Optional.empty()
                    : Optional.ofNullable(yaml.readValue(text.get(), DemoMember.class));
        } catch (IOException e) {
            throw new UncheckedIOException("reading the demo member of site " + siteId, e);
        } catch (JacksonException unparsable) {
            // An unreadable file is an error, never "this member has no second factor". The message may quote the file.
            throw new UncheckedIOException("reading the demo member of site " + siteId, new IOException("not readable"));
        }
    }

    /** Starts over with a new secret, not active yet. */
    public void start(String siteId, String siteName) {
        synchronized (lockFor(siteId)) {
            write(siteId, new DemoMember(codes.begin(siteName, "demo-member").sealedSecret(), false, 0, 0, List.of()));
        }
    }

    /** The QR code to show, only while the member is not active. */
    public Optional<CodeSetup> setup(String siteId, String siteName) {
        return member(siteId).filter(m -> !m.active() && codes.readable(m.sealedSecret()))
                .map(m -> codes.again(m.sealedSecret(), siteName, "demo-member"));
    }

    public Checked check(String siteId, String typed) {
        synchronized (lockFor(siteId)) {
            DemoMember member = member(siteId).orElse(null);
            if (member == null) {
                return new Checked(Answer.NO_MEMBER, List.of());
            }
            String recovery = codes.recoveryHash(typed).orElse(null);
            if (recovery != null && member.recovery().contains(recovery)) {
                write(siteId, new DemoMember(member.sealedSecret(), true, member.lastStep(), 0,
                        member.recovery().stream().filter(hash -> !hash.equals(recovery)).toList()));
                return new Checked(Answer.RECOVERY_USED, List.of());
            }
            if (!codes.readable(member.sealedSecret())) {
                return new Checked(Answer.UNREADABLE, List.of());
            }
            if (member.wrong() >= MAX_WRONG) {
                return new Checked(Answer.REFUSED, List.of());
            }
            OptionalLong step = codes.verify(member.sealedSecret(), typed, member.lastStep());
            if (step.isEmpty()) {
                write(siteId, new DemoMember(member.sealedSecret(), member.active(), member.lastStep(), member.wrong() + 1,
                        member.recovery()));
                return new Checked(Answer.WRONG, List.of());
            }
            List<String> fresh = member.active() ? List.of() : codes.newRecoveryCodes();
            write(siteId, new DemoMember(member.sealedSecret(), true, step.getAsLong(), 0, member.active()
                    ? member.recovery() : fresh.stream().map(code -> codes.recoveryHash(code).orElseThrow()).toList()));
            return new Checked(Answer.ACCEPTED, fresh);
        }
    }

    public void remove(String siteId) {
        synchronized (lockFor(siteId)) {
            try {
                files.delete(siteId, FILE);
            } catch (IOException e) {
                throw new UncheckedIOException("removing the demo member of site " + siteId, e);
            }
        }
    }

    private Object lockFor(String siteId) {
        return locks.computeIfAbsent(siteId, id -> new Object());
    }

    private void write(String siteId, DemoMember member) {
        try {
            files.writeText(siteId, FILE, yaml.writeValueAsString(member));
        } catch (IOException e) {
            throw new UncheckedIOException("storing the demo member of site " + siteId, e);
        }
    }
}
