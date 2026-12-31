package mx.quest.runway.sso;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.SignInProvider;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInResult.Outcome;
import mx.quest.runway.spi.model.SignInStart;
import mx.quest.runway.spi.service.ExternalSignIn;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.ClusterGuard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a plugin gets, and what it cannot do with it. */
class ExternalSignInImplTest {

    private static final String BACK = "https://acme.test/members/back";

    @TempDir
    Path external;
    private final FakeProvider provider = new FakeProvider();
    private SsoSettingsStore settings;
    private SsoSecrets secrets;
    private SecretCipher cipher;
    private ExternalSignIn members;
    private ExternalSignIn other;

    @BeforeEach
    void start() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        SiteStore sites = new SiteStore(layout, new YamlStore());
        for (String id : List.of("acme", "beta")) {
            sites.save(new Site(id, id, List.of(id + ".test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        }
        settings = new SsoSettingsStore(layout, new YamlStore(), new StaticListableBeanFactory().getBeanProvider(ClusterGuard.class));
        mx.quest.runway.security.RunwaySecurityProperties security = new mx.quest.runway.security.RunwaySecurityProperties();
        security.setSecretKey("a long platform key for the tests");
        cipher = new mx.quest.runway.crypto.AesGcmSecretCipher(security);
        secrets = new SsoSecrets(cipher);
        OidcClient client = new OidcClient();
        members = new ExternalSignInImpl("members", settings, secrets, client, sites);
        other = new ExternalSignInImpl("other", settings, secrets, client, sites);
        offer(true, "acme", "beta");
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    private void offer(boolean toPlugins, String... sites) {
        settings.change(now -> new SsoSettings(List.of(new SsoSettings.Provider("idp", "Example", provider.issuer(),
                FakeProvider.CLIENT, secrets.sealClientSecret("idp", FakeProvider.SECRET), true, false, java.util.Arrays
                .stream(sites).map(site -> new SsoSettings.Use(site, true, false, null, toPlugins)).toList()))));
    }

    private Map<String, List<String>> answer(SignInStart start) {
        Map<String, String> asked = FakeProvider.form(URI.create(start.address()).getRawQuery());
        provider.nonce = asked.get("nonce");
        provider.challenge = asked.get("code_challenge");
        provider.returnAddress = asked.get("redirect_uri");
        assertThat(asked.get("redirect_uri")).isEqualTo(BACK + "?sso=idp");
        return Map.of("sso", List.of("idp"), "code", List.of("a-code"), "state", List.of(asked.get("state")));
    }

    @Test
    void aMemberIsRecognizedAndThePluginSeesNoTokenOrSecret() {
        assertThat(members.providers("acme")).containsExactly(new SignInProvider("idp", "Example"));
        SignInStart start = members.begin("acme", "idp", BACK);
        assertThat(start.address()).startsWith(provider.issuer() + "/authorize?").doesNotContain(FakeProvider.SECRET);
        SignInResult result = members.finish("acme", start.sealedState(), answer(start));
        assertThat(result.outcome()).isEqualTo(Outcome.OK);
        assertThat(result.identity().orElseThrow()).satisfies(person -> {
            assertThat(person.issuer()).isEqualTo(provider.issuer());
            assertThat(person.subject()).isEqualTo("person-1");
            assertThat(person.name()).isEqualTo("Ana Example");
            assertThat(person.emailVerified()).isFalse();
        });
        assertThat(provider.asked.get("code_verifier")).hasSizeGreaterThanOrEqualTo(43);
        assertThat(start.address()).as("what redeems the code stays sealed").doesNotContain(provider.asked.get("code_verifier"));
    }

    /** The browser keeps the sealed state, so nothing but its own time ends it. */
    @Test
    void aStartLastsTenMinutes() {
        SignInStart start = members.begin("acme", "idp", BACK);
        Map<String, List<String>> answer = answer(start);
        String text = secrets.openFor("members", start.sealedState()).orElseThrow();
        String kept = text.substring(0, text.lastIndexOf('|') + 1);
        long now = System.currentTimeMillis();
        for (long at : new long[] {now - 11 * 60_000, now + 11 * 60_000}) {
            assertThat(members.finish("acme", secrets.sealFor("members", kept + at), answer).outcome())
                    .isEqualTo(Outcome.EXPIRED);
        }
        assertThat(provider.tokenRequests).hasValue(0);
        assertThat(members.finish("acme", secrets.sealFor("members", kept + (now - 9 * 60_000)), answer).outcome())
                .isEqualTo(Outcome.OK);
    }

    @Test
    void aStartCountsOnlyForItsPluginItsSiteAndItsBrowser() {
        SignInStart start = members.begin("acme", "idp", BACK);
        Map<String, List<String>> answer = answer(start);
        assertThat(other.finish("acme", start.sealedState(), answer).outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(members.finish("beta", start.sealedState(), answer).outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(members.finish("acme", members.begin("acme", "idp", BACK).sealedState(), answer).outcome())
                .isEqualTo(Outcome.EXPIRED);
        for (String junk : new String[] {null, "", "x", "ENC(x)", "ENC(" + "|".repeat(8) + ")"}) {
            assertThat(members.finish("acme", junk, answer).outcome()).isEqualTo(Outcome.EXPIRED);
        }
        assertThat(members.finish("acme", start.sealedState(), Map.of()).outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(members.finish("acme", start.sealedState(), null).outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(provider.tokenRequests).hasValue(0);
        assertThat(members.finish("acme", start.sealedState(), Map.of("sso", List.of("idp"), "state", answer.get("state"), "error",
                List.of("access_denied"))).outcome()).isEqualTo(Outcome.DENIED);
        offer(false, "acme");
        assertThat(members.finish("acme", start.sealedState(), answer).outcome()).isEqualTo(Outcome.EXPIRED);
    }

    @Test
    void aLyingOrSilentProviderIsAnOutcome() {
        SignInStart start = members.begin("acme", "idp", BACK);
        provider.token = token -> token.substring(0, token.length() - 8) + "AAAAAAAA";
        assertThat(members.finish("acme", start.sealedState(), answer(start)).outcome()).isEqualTo(Outcome.FAILED);
        provider.tokenStatus = 500;
        assertThat(members.finish("acme", start.sealedState(), answer(start)).outcome()).isEqualTo(Outcome.UNAVAILABLE);
    }

    @Test
    void onlyWhatTheOperatorOffersAndOnlyBackToTheSite() {
        for (String away : new String[] {null, "", "/back", "https://beta.test/back", "https://acme.test.evil.test/", "ftp://acme.test/",
                "https://u@acme.test/", "https://acme.test/?x=1", "https://acme.test/#x", "javascript:alert(1)"}) {
            assertThatThrownBy(() -> members.begin("acme", "idp", away)).as("%s", away)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> members.begin("acme", "nobody", BACK)).isInstanceOf(IllegalStateException.class);
        assertThat(members.providers(null)).isEmpty();
        assertThat(members.providers(SsoSettings.PLATFORM)).isEmpty();
        offer(false, "acme");
        assertThat(members.providers("acme")).isEmpty();
        assertThatThrownBy(() -> members.begin("acme", "idp", BACK)).isInstanceOf(IllegalStateException.class);
    }

    /** A site administrator can have any text encrypted as a setting of the site, and read the result in a backup. */
    @Test
    void whatSomebodyHadEncryptedAsASettingIsNoSealedState() {
        SignInStart start = members.begin("acme", "idp", BACK);
        Map<String, List<String>> answer = answer(start);
        String text = secrets.openFor("members", start.sealedState()).orElseThrow();
        assertThat(members.finish("acme", cipher.encrypt(text), answer).outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(members.finish("acme", cipher.seal("one-time codes of plugin|members", text), answer).outcome())
                .isEqualTo(Outcome.EXPIRED);
        assertThatThrownBy(() -> cipher.decrypt(start.sealedState())).isInstanceOf(IllegalStateException.class);
        assertThat(secrets.clientSecret(new SsoSettings.Provider("idp", "x", "https://x.test", "c", start.sealedState(), true,
                false, List.of()))).isEmpty();
        assertThat(members.finish("acme", start.sealedState(), answer).outcome()).isEqualTo(Outcome.OK);
    }

    @Test
    void anAnswerAtAnotherProvidersAddressIsRefused() {
        SignInStart start = members.begin("acme", "idp", BACK);
        Map<String, List<String>> answer = new java.util.HashMap<>(answer(start));
        answer.put("sso", List.of("other"));
        assertThat(members.finish("acme", start.sealedState(), answer).outcome()).isEqualTo(Outcome.EXPIRED);
        answer.remove("sso");
        assertThat(members.finish("acme", start.sealedState(), answer).outcome()).isEqualTo(Outcome.EXPIRED);
        assertThat(provider.tokenRequests).hasValue(0);
    }
}
