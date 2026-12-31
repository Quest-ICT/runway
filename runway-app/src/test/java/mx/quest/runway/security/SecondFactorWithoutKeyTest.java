package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import mx.quest.runway.crypto.AesGcmSecretCipher;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.ClusterGuard;
import mx.quest.runway.twofactor.SignInSettings;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.twofactor.TwoFactorStore;
import mx.quest.runway.twofactor.TwoFactorTestCodes;

/**
 * A server that lost its secret key, on a console that requires a second factor. None can be set up, so whoever has none is
 * let in rather than locked out. Whoever has one is still asked for it: only their recovery codes can be checked now.
 */
@SpringBootTest
class SecondFactorWithoutKeyTest {

    private static final String PASSWORD = "Sup3r-Secret-9";
    private static final String SECRET = TwoFactorTestCodes.newSecret();
    private static List<String> recovery;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-2f-no-key");
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PASSWORD);
        UserStore users = new UserStore(new YamlStore());
        for (String name : List.of("root", "protected")) {
            users.save(external.resolve("app-users.yml"), new User(name, name, hash, name, "", true, name.equals("root"),
                    Realm.APPLICATION, Set.of(name.equals("root") ? Roles.SYSTEM_SUPERADMIN : Roles.SYSTEM_ADMIN), List.of()));
        }
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        RunwaySecurityProperties whileItHadItsKey = new RunwaySecurityProperties();
        whileItHadItsKey.setSecretKey("a long platform key for the tests");
        recovery = new TwoFactorService(new TwoFactorStore(StorageLayout.from(props), new YamlStore(), ClusterGuard.singleNode()),
                new AesGcmSecretCipher(whileItHadItsKey), new StaticListableBeanFactory().getBeanProvider(ClusterGuard.class))
                .enable(AccountRef.platform("protected"), SECRET, TwoFactorTestCodes.current(SECRET)).orElseThrow();
        registry.add("runway.storage.external", external::toString);
        registry.add("runway.security.app-master-id", () -> "root");
        registry.add("runway.security.secret-key", () -> "");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SignInSettingsStore settings;
    @Autowired
    private TwoFactorService twoFactor;

    private MockMvc mvc;
    private final MockHttpSession session = new MockHttpSession();

    @BeforeEach
    void theConsoleRequiresOne() throws IOException {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        settings.changePlatform(s -> new SignInSettings(true, null, true));
        assertThat(twoFactor.available()).isFalse();
    }

    private String send(MockHttpServletRequestBuilder form) throws Exception {
        return mvc.perform(form.session(session).with(csrf())).andReturn().getResponse().getRedirectedUrl();
    }

    private String password(String name) throws Exception {
        return send(post("/app/login").param("username", name).param("password", PASSWORD));
    }

    private boolean inside() throws Exception {
        return mvc.perform(get("/__app/account").session(session)).andReturn().getResponse().getStatus() == 200;
    }

    @Test
    void whoHasNoneComesInWithThePassword() throws Exception {
        assertThat(password("root")).isEqualTo("/__app");
        assertThat(inside()).isTrue();
    }

    @Test
    void whoHasOneIsAskedAndOnlyARecoveryCodeLetsThemIn() throws Exception {
        assertThat(password("protected")).isEqualTo("/app/login");
        assertThat(inside()).isFalse();
        assertThat(send(post("/app/login").param("code", TwoFactorTestCodes.current(SECRET))))
                .isEqualTo("/app/login?code=unreadable");
        assertThat(inside()).isFalse();
        assertThat(send(post("/app/login").param("code", recovery.getFirst()))).isEqualTo("/__app");
        assertThat(inside()).isTrue();
    }
}
