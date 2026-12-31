package mx.quest.runway.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hazelcast.config.Config;
import com.hazelcast.config.JoinConfig;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoTestPeople;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.ClusterGuard;
import mx.quest.runway.twofactor.Enrolment;
import mx.quest.runway.twofactor.TwoFactorStore;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Two nodes of a real two-member grid over one data folder: nobody's second factor is lost, and a code is used once. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TwoFactorTwoNodeTest {

    private static final int PORT_A = 15911;
    private static final int PORT_B = 15912;

    @TempDir
    Path root;
    private HazelcastInstance nodeA;
    private HazelcastInstance nodeB;

    @BeforeAll
    void start() {
        String cluster = "rw-2fa-test-" + System.nanoTime();
        nodeA = member(cluster, PORT_A);
        nodeB = member(cluster, PORT_B);
        Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> nodeB.getCluster().getMembers().size() == 2);
    }

    @AfterAll
    void stop() {
        nodeA.shutdown();
        nodeB.shutdown();
    }

    private static HazelcastInstance member(String cluster, int port) {
        Config config = new Config().setClusterName(cluster);
        config.setProperty("hazelcast.phone.home.enabled", "false");
        JoinConfig join = config.getNetworkConfig().setPort(port).setPortAutoIncrement(false).getJoin();
        join.getAutoDetectionConfig().setEnabled(false);
        join.getMulticastConfig().setEnabled(false);
        join.getTcpIpConfig().setEnabled(true).setMembers(List.of("127.0.0.1:" + PORT_A, "127.0.0.1:" + PORT_B));
        return Hazelcast.newHazelcastInstance(config);
    }

    /** A node's own store: it shares nothing with the other's but the files and the grid. */
    private TwoFactorStore store(ClusterGuard guard) {
        StorageProperties props = new StorageProperties();
        props.setExternal(root);
        return new TwoFactorStore(StorageLayout.from(props), new YamlStore(), guard);
    }

    @Test
    void changesMadeOnBothNodesAtOnceAllSurvive() throws Exception {
        List<TwoFactorStore> nodes = List.of(store(new HazelcastClusterGuard(nodeA)), store(new HazelcastClusterGuard(nodeB)));
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                String id = "user-" + i;
                TwoFactorStore node = nodes.get(i % 2);
                writes.add(pool.submit(() -> node.update(AccountRef.platform(id), none -> new Enrolment(id, "e", "ENC(x)",
                        List.of(), 1, 0, 0, 0, List.of()))));
            }
            for (Future<?> write : writes) {
                write.get(60, TimeUnit.SECONDS);
            }
        }
        assertThat(nodes.get(0).list(null)).hasSize(80);
    }

    /** The links to providers are written under the same lock. */
    @Test
    void linksAddedOnBothNodesAtOnceAllSurvive() throws Exception {
        List<SsoLinkStore> nodes = List.of(links(new HazelcastClusterGuard(nodeA)), links(new HazelcastClusterGuard(nodeB)));
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                String id = "user-" + i;
                SsoLinkStore node = nodes.get(i % 2);
                writes.add(pool.submit(() -> node.add(AccountRef.platform(id), Realm.APPLICATION,
                        SsoTestPeople.person("https://idp.example", id), false, 1)));
            }
            for (Future<?> write : writes) {
                write.get(60, TimeUnit.SECONDS);
            }
        }
        assertThat(links(ClusterGuard.singleNode()).list(null)).hasSize(80);
    }

    private SsoLinkStore links(ClusterGuard guard) {
        StorageProperties props = new StorageProperties();
        props.setExternal(root);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("guard", guard);
        return new SsoLinkStore(StorageLayout.from(props), new YamlStore(), beans.getBeanProvider(ClusterGuard.class));
    }

    @Test
    void aKeyIsClaimedOnceAndALockTheOtherNodeHoldsRefusesTheChange() throws Exception {
        ClusterGuard a = new HazelcastClusterGuard(nodeA);
        ClusterGuard b = new HazelcastClusterGuard(nodeB);
        assertThat(a.claim("k")).isTrue();
        assertThat(b.claim("k")).isFalse();
        try (var other = Executors.newSingleThreadExecutor(); ClusterGuard.Held held = a.hold("file")) {
            assertThatThrownBy(() -> other.submit(() -> b.hold("file")).get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(java.io.UncheckedIOException.class);
        }
        try (ClusterGuard.Held free = b.hold("file")) {
            assertThat(free).isNotNull();
        }
    }

    /** A change or a code that the other nodes cannot be asked about is refused, never made alone. */
    @Test
    void aGridThatDoesNotAnswerRefusesTheChangeAndTheCode() {
        Config alone = new Config().setClusterName("rw-2fa-alone-" + System.nanoTime());
        alone.setProperty("hazelcast.phone.home.enabled", "false");
        JoinConfig join = alone.getNetworkConfig().setPort(PORT_B + 1).getJoin();
        join.getAutoDetectionConfig().setEnabled(false);
        join.getMulticastConfig().setEnabled(false);
        HazelcastInstance stopped = Hazelcast.newHazelcastInstance(alone);
        ClusterGuard guard = new HazelcastClusterGuard(stopped);
        assertThat(guard.claim("before")).isTrue();
        guard.hold("before").close();
        stopped.shutdown();
        assertThat(guard.claim("after")).isFalse();
        assertThatThrownBy(() -> guard.hold("after")).isInstanceOf(java.io.UncheckedIOException.class)
                .hasMessageContaining("after was not changed");
    }
}
