package mx.quest.runway.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import com.hazelcast.topic.ITopic;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import mx.quest.runway.event.ClusterReplay;
import mx.quest.runway.platform.PlatformSettingsChangedEvent;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.SsoAccounts;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.ClusterGuard;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.twofactor.TwoFactorStore;
import mx.quest.runway.twofactor.TwoFactorTestCodes;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.session.MapSession;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The positive counterpart to the two gating tests: with clustering enabled AND the platform ACTIVE (an
 * {@code app-master-id} pinned), {@link ClusterConfig} activates and wires a real embedded {@link
 * HazelcastInstance}, the hand-rolled {@link SessionRepository}, and the {@code springSessionRepositoryFilter}
 * from {@code @EnableSpringHttpSession}. It boots a genuine single-member Hazelcast grid inside the test JVM (an
 * isolated cluster name; {@code port-auto-increment} so it never clashes) and confirms the sessions map is live
 * and its {@code max-idle-seconds} was sourced from the configured session TTL. It also follows a change of the
 * platform settings out to the topic and back in, through the beans as Spring wired them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ClusterEnabledActiveTest {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-cluster-active");
        YamlStore yaml = new YamlStore();
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Cluster-Active-7");
        new UserStore(yaml).save(external.resolve("app-users.yml"),
                new User("app-master", "root", hash, "Root", "", true, true, Realm.APPLICATION,
                        Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", external::toString);
        registry.add("runway.security.app-master-id", () -> "app-master"); // -> ACTIVE mode
        registry.add("runway.security.secret-key", () -> "a long platform key for the tests");

        // Clustering ON, but on an ISOLATED single-member grid so the test never joins a real cluster and
        // never fights for a fixed port.
        registry.add("runway.cluster.enabled", () -> "true");
        registry.add("runway.cluster.cluster-name", () -> "rw-active-test-" + System.nanoTime());
        registry.add("runway.cluster.topology", () -> "embedded");
        registry.add("runway.cluster.embedded.discovery", () -> "tcp-ip");
        registry.add("runway.cluster.embedded.port", () -> "16801");
        registry.add("runway.cluster.embedded.port-auto-increment", () -> "true");
        registry.add("runway.cluster.session-ttl", () -> "20m");
    }

    @Autowired
    private ApplicationContext context;
    @Autowired
    private HazelcastInstance hazelcast;
    @Autowired
    private SessionRepository<MapSession> sessionRepository;
    @Autowired
    private RunwayClusterProperties cluster;
    @Autowired
    private PlatformSettingsStore platform;
    @Autowired
    private StorageLayout layout;
    @Autowired
    private TwoFactorService twoFactor;
    @Autowired
    private TwoFactorStore codes;
    @Autowired
    private SsoLinkStore links;
    @Autowired
    private SsoSettingsStore sso;
    @Autowired
    private SsoAccounts accounts;

    @Test
    void theClusterBeansAreWiredAndTheSessionMapIsLive() {
        assertEquals(1, context.getBeanNamesForType(ClusterConfig.class).length, "ClusterConfig should activate");
        assertEquals(1, context.getBeanNamesForType(ClusterEventRelay.class).length,
                "ClusterEventRelay should activate alongside ClusterConfig when enabled+active");
        assertNotNull(hazelcast, "a HazelcastInstance must be wired");
        assertNotNull(sessionRepository, "the hand-rolled session repository must be wired");
        assertTrue(context.containsBean("springSessionRepositoryFilter"),
                "@EnableSpringHttpSession must register the Spring Session filter when active");

        // The repository round-trips a session through the real embedded grid.
        MapSession created = sessionRepository.createSession();
        assertEquals(java.time.Duration.ofMinutes(20), created.getMaxInactiveInterval(),
                "createSession stamps the configured session-ttl");
        created.setAttribute("hello", "world");
        sessionRepository.save(created);
        MapSession found = sessionRepository.findById(created.getId());
        assertNotNull(found);
        assertEquals("world", found.getAttribute("hello"));

        // The sessions map's idle-eviction was sourced from the configured TTL (20m = 1200s).
        assertEquals(1200, hazelcast.getConfig().getMapConfig("runway.sessions").getMaxIdleSeconds(),
                "sessions map max-idle-seconds must equal the configured TTL in seconds");
    }

    /**
     * The whole way out, with the application's own beans: the store's change becomes an event, the relay hears it and
     * the other nodes get one message. A save that changes nothing sends none.
     */
    @Test
    void aChangeOfThePlatformSettingsIsSentToTheOtherNodes() {
        List<ClusterEventEnvelope> sent = new CopyOnWriteArrayList<>();
        ITopic<ClusterEventEnvelope> topic = hazelcast.getTopic(cluster.getEventsTopicName());
        UUID listener = topic.addMessageListener(message -> sent.add(message.getMessageObject()));
        try {
            platform.update(now -> now.withDefaultSiteId("sent"));
            platform.update(now -> now.withDefaultSiteId("sent"));
            // The topic keeps one sender's order, so whatever the second save had sent arrives before this mark.
            ClusterEventEnvelope mark = ClusterEventEnvelope.pageChanged("mark", "mark", "test");
            topic.publish(mark);
            await().atMost(Duration.ofSeconds(20)).until(() -> sent.stream().anyMatch(e -> "mark".equals(e.getSiteId())));
            assertThat(sent).extracting(ClusterEventEnvelope::getKind).containsExactly(
                    ClusterEventEnvelope.Kind.PLATFORM_SETTINGS_CHANGED, ClusterEventEnvelope.Kind.PAGE_CHANGED);
        } finally {
            topic.removeMessageListener(listener);
        }
    }

    /** And the way in: another node wrote the shared file, and its message makes this node read it again. */
    @Test
    void anotherNodesChangeOfThePlatformSettingsIsReadAgain() throws IOException {
        platform.update(now -> now.withDefaultSiteId("before"));
        new YamlStore().write(layout.external().resolve("platform.yml"), platform.get().withDefaultSiteId("after"));
        assertEquals("before", platform.get().defaultSiteId(), "nobody said that the file changed");
        context.publishEvent(new PlatformSettingsChangedEvent());
        assertEquals("before", platform.get().defaultSiteId(), "this node's own change is already in the cache");
        ClusterReplay.run(() -> context.publishEvent(new PlatformSettingsChangedEvent()));
        assertEquals("after", platform.get().defaultSiteId());
    }

    /**
     * Without this bean the stores and the code check fall back to a guard for one node, without a word. So it is not enough
     * that the bean exists: a change must wait for a lock that somebody else in the grid holds.
     */
    @Test
    void theSignInStoresAndTheCodesAskTheGrid() throws Exception {
        assertThat(context.getBeansOfType(ClusterGuard.class).values()).singleElement()
                .isInstanceOf(HazelcastClusterGuard.class);
        IMap<String, Boolean> locks = hazelcast.getMap("runway-two-factor-locks");
        List<String> files = List.of("two-factor.yml", SsoLinkStore.FILE, SsoSettingsStore.FILE);
        files.forEach(locks::lock);
        AccountRef nobody = AccountRef.platform("nobody");
        List<CompletableFuture<Void>> changes = List.of(
                CompletableFuture.runAsync(() -> codes.update(nobody, none -> none), Thread::startVirtualThread),
                CompletableFuture.runAsync(() -> links.forget(nobody, Realm.APPLICATION), Thread::startVirtualThread),
                CompletableFuture.runAsync(() -> sso.change(now -> now), Thread::startVirtualThread));
        try {
            assertThatThrownBy(() -> CompletableFuture.anyOf(changes.toArray(CompletableFuture[]::new))
                    .get(700, TimeUnit.MILLISECONDS)).as("none is made meanwhile").isInstanceOf(TimeoutException.class);
        } finally {
            files.forEach(locks::unlock);
        }
        CompletableFuture.allOf(changes.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);

        AccountRef root = AccountRef.platform("app-master");
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(root, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        TwoFactorTestCodes.forgetUsedCodes(codes, root);
        int before = hazelcast.getMap("runway-two-factor-claims").size();
        assertThat(twoFactor.verify(root, TwoFactorTestCodes.current(secret)).result().ok()).isTrue();
        assertThat(hazelcast.getMap("runway-two-factor-claims").size()).as("the other nodes know the code was used")
                .isEqualTo(before + 1);
        assertThat(ReflectionTestUtils.getField(accounts, "cluster")).as("nor do two nodes make one person two accounts")
                .isInstanceOf(HazelcastClusterGuard.class);
    }
}
