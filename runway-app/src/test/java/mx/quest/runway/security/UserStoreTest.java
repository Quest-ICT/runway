package mx.quest.runway.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The user-store primitive: round-trips, upsert-by-id, case-insensitive lookup, eviction, forward-compat. */
class UserStoreTest {

    private static User user(String id, String username) {
        return new User(id, username, "$argon2id$" + id, "Name", "e@x", true, false, Realm.APPLICATION,
                Set.of("SYSTEMADMIN"), List.of());
    }

    private static Path file(Path tmp) {
        return tmp.resolve("app-users.yml");
    }

    @Test
    void savesAndFindsAcrossARoundTrip(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);

        store.save(file, user("u-1", "alice"));
        store.save(file, user("u-2", "bob"));

        assertEquals(2, store.list(file).size());
        assertEquals("u-1", store.findByUsername(file, "ALICE").orElseThrow().principalId(), "login is case-insensitive");
        assertEquals("bob", store.findByPrincipalId(file, "u-2").orElseThrow().username());
        assertTrue(store.findByUsername(file, "nobody").isEmpty());
    }

    @Test
    void saveUpsertsByPrincipalIdRatherThanDuplicating(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);

        store.save(file, user("u-1", "alice"));
        store.save(file, user("u-1", "alice-renamed")); // same id, new username

        assertEquals(1, store.list(file).size());
        assertEquals("alice-renamed", store.findByPrincipalId(file, "u-1").orElseThrow().username());
    }

    @Test
    void saveEvictsTheCacheSoReadsSeeTheLatest(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);

        store.save(file, user("u-1", "alice"));
        assertEquals(1, store.list(file).size()); // populates the cache
        store.save(file, user("u-2", "bob"));
        assertEquals(2, store.list(file).size(), "the cache was evicted on save");
    }

    @Test
    void deleteRemovesByIdAndReportsWhetherAnythingWentAway(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);
        store.save(file, user("u-1", "alice"));

        assertTrue(store.delete(file, "u-1"));
        assertFalse(store.delete(file, "u-1"), "second delete finds nothing");
        assertTrue(store.list(file).isEmpty());
    }

    @Test
    void anAbsentFileIsAnEmptyStore(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        assertTrue(store.list(file(tmp)).isEmpty());
        assertTrue(store.findByUsername(file(tmp), "alice").isEmpty());
    }

    @Test
    void toleratesUnknownYamlKeys(@TempDir Path tmp) throws IOException {
        Path file = file(tmp);
        Files.writeString(file,
                "users:\n- principalId: u-1\n  username: alice\n  realm: APPLICATION\n  enabled: true\n  futureKey: 42\n",
                StandardCharsets.UTF_8);

        // Forward-compatible parsing: an unknown key from a newer version must not break the read.
        assertEquals("alice", new UserStore(new YamlStore()).findByUsername(file, "alice").orElseThrow().username());
    }

    @Test
    void updateChangesTheRecordInTheFileAndNeverCreatesOne(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);
        store.save(file, user("u-1", "alice"));
        assertEquals("alice", store.findByPrincipalId(file, "u-1").orElseThrow().username()); // cached here
        new UserStore(new YamlStore()).update(file, "u-1", user -> user.withEnabled(false)); // another writer

        User updated = store.update(file, "u-1", user -> user.withPasswordHash("new")).orElseThrow();
        assertFalse(updated.enabled(), "the change sees the record as it is in the file, not as it was cached");
        assertEquals("new", store.findByPrincipalId(file, "u-1").orElseThrow().passwordHash());

        assertTrue(store.update(file, "u-9", user -> user.withEnabled(true)).isEmpty());
        assertEquals(1, store.list(file).size(), "an unknown user is not created");
    }

    /** What a change reads through the store, while it holds the file, is the file as it is: a rule may depend on it. */
    @Test
    void aChangeSeesTheFileThroughTheStoreToo(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);
        store.save(file, user("u-1", "alice"));
        store.save(file, user("u-2", "bob"));
        store.update(file, "u-1", user -> {
            store.list(file); // caches the list from before this change, as a reader at this moment would
            return user.withEnabled(false);
        });
        store.update(file, "u-2", user -> {
            assertFalse(store.findByPrincipalId(file, "u-1").orElseThrow().enabled(), "the change before is seen");
            return user;
        });
        new UserStore(new YamlStore()).update(file, "u-1", user -> user.withPasswordHash("another-node"));
        store.delete(file, "u-2", user -> assertEquals("another-node",
                store.findByPrincipalId(file, "u-1").orElseThrow().passwordHash()));
    }

    @Test
    void updateKeepsLoginNamesUniqueAndIdsFixed(@TempDir Path tmp) {
        UserStore store = new UserStore(new YamlStore());
        Path file = file(tmp);
        store.save(file, user("u-1", "alice"));
        store.save(file, user("u-2", "bob"));
        org.junit.jupiter.api.Assertions.assertThrows(UsernameTakenException.class,
                () -> store.update(file, "u-2", user -> user("u-2", "ALICE")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> store.update(file, "u-2", user -> user("u-3", "carol")));
        assertEquals("bob", store.findByPrincipalId(file, "u-2").orElseThrow().username());
    }

    /**
     * Outside the places that create a user, code changes users through {@code update}: a {@code save} of a record
     * read earlier would undo what changed since.
     */
    @Test
    void onlyCreatesSaveAWholeUser() throws IOException {
        java.util.Set<String> creators = java.util.Set.of("UserStore.java", "AppUserStore.java", "SiteUserStore.java",
                "TenantMasterStore.java", "TenantProvisioning.java", "WizardService.java", "AppUserOperations.java",
                "SiteUserOperations.java", "SsoAccounts.java");
        java.util.regex.Pattern save = java.util.regex.Pattern.compile("(?i)(users|masters)(\\.|::)save\\b");
        try (java.util.stream.Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                String text = Files.readString(source);
                long saves = save.matcher(text).results().count();
                String name = source.getFileName().toString();
                assertTrue(saves == 0 || creators.contains(name), name + " saves a whole user record");
                // A provider's rule makes a platform user or a site's: one create in each store.
                assertTrue(saves <= (name.equals("SsoAccounts.java") ? 2 : 1),
                        name + " saves whole user records in more than its one create");
            }
        }
    }
}
