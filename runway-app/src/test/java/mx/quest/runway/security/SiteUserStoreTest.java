package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/** What a site's own file is not believed about: a superadmin's id, a superadmin's marks. Over the real stores. */
class SiteUserStoreTest {

    private static final String SITE = "alpha";

    @TempDir
    Path external;
    private StorageLayout layout;
    private UserStore users;
    private SiteUserStore siteUsers;
    private TenantMasterStore masters;
    private Path file;

    @BeforeEach
    void setUp() throws Exception {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        users = new UserStore(new YamlStore());
        siteUsers = new SiteUserStore(layout, users);
        masters = new TenantMasterStore(layout, users);
        file = layout.siteDir(SITE).resolve("users.yml");
        Files.createDirectories(file.getParent());
        users.save(TenantMasterStore.file(layout), user("maria-id", "maria", true, "bravo"));
    }

    @Test
    void aRecordWithASuperadminsIdIsNotThere() throws Exception {
        users.save(file, user("maria-id", "maria", false));
        users.save(file, user("ed-id", "ed", false));
        String before = Files.readString(file);

        assertThat(siteUsers.findByUsername(SITE, "maria")).isEmpty();
        assertThat(siteUsers.findByPrincipalId(SITE, "maria-id")).isEmpty();
        assertThat(siteUsers.list(SITE)).extracting(User::username).containsExactly("ed");
        assertThat(siteUsers.update(SITE, "maria-id", stored -> stored.withPasswordHash("$new"))).isEmpty();
        assertThat(file).hasContent(before);
        assertThat(masters.findByPrincipalId("maria-id").orElseThrow().passwordHash()).isEqualTo("$h");
    }

    /** Its name is free for a site user, who can then sign in with it, and the next change of the users removes it. */
    @Test
    void itsNameIsFreeAndTheNextChangeRemovesIt() {
        users.save(file, user("maria-id", "maria", false));
        siteUsers.save(SITE, user("other-id", "Maria", false));
        assertThat(siteUsers.findByUsername(SITE, "maria").orElseThrow().principalId()).isEqualTo("other-id");
        assertThat(users.list(file)).extracting(User::principalId).containsExactly("other-id");

        users.save(file, user("maria-id", "mia", false));
        siteUsers.update(SITE, "other-id", stored -> user("other-id", "mia", false));
        assertThat(users.list(file)).extracting(User::username).containsExactly("mia");
    }

    /** The superadmin herself can be assigned to the site: no screen could take the record out of the way. */
    @Test
    void itDoesNotKeepASuperadminFromTheSite() {
        users.save(file, user("maria-id", "maria", false));
        masters.update("maria-id", stored -> user("maria-id", "maria", true, "bravo", SITE));
        assertThat(masters.assignedTo(SITE)).extracting(User::username).containsExactly("maria");

        users.save(file, user("maria-id", "pia", false));
        masters.save(user("pia-id", "pia", true, SITE));
        assertThat(masters.assignedTo(SITE)).hasSize(2);
        users.save(file, user("ed-id", "ed", false));
        assertThatThrownBy(() -> masters.save(user("x-id", "ed", true, SITE)))
                .as("a real user's name stays taken").isInstanceOf(UsernameTakenException.class);
    }

    @Test
    void eachIsSaidOnceInTheLog() {
        ListAppender<ILoggingEvent> said = new ListAppender<>();
        said.start();
        Logger logger = (Logger) LoggerFactory.getLogger(SiteUserStore.class);
        logger.addAppender(said);
        try {
            users.save(file, user("maria-id", "maria", false));
            users.save(file, user("boss-id", "boss", true, "bravo"));
            users.save(file, user("ed-id", "ed", false));
            siteUsers.list(SITE);
            siteUsers.list(SITE);
            siteUsers.findByUsername(SITE, "boss");
            assertThat(siteUsers.findByUsername(SITE, "boss").orElseThrow().master()).isFalse();
        } finally {
            logger.detachAppender(said);
        }
        assertThat(said.list).extracting(ILoggingEvent::getFormattedMessage).hasSize(2)
                .anyMatch(line -> line.contains("'maria'") && line.contains("ignored"))
                .anyMatch(line -> line.contains("'boss'") && line.contains("ordinary user"));
    }

    /** Without the superadmins' file nobody can tell whose id a record has: nobody is found, rather than anybody. */
    @Test
    void aDamagedSuperadminsFileStopsTheSitesToo() throws Exception {
        users.save(file, user("ed-id", "ed", false));
        Files.writeString(TenantMasterStore.file(layout), "users: [{");
        users.evict(TenantMasterStore.file(layout));
        assertThatThrownBy(() -> siteUsers.findByPrincipalId(SITE, "ed-id")).isInstanceOf(UncheckedIOException.class);
    }

    private static User user(String id, String username, boolean master, String... sites) {
        return new User(id, username, "$h", username, "", true, master, Realm.TENANT,
                Set.of(master ? Roles.SUPERADMIN : Roles.OPERATOR), List.of(sites));
    }
}
