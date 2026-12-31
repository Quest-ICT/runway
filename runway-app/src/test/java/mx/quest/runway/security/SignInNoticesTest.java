package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import mx.quest.runway.console.OperatorMessageSource;
import mx.quest.runway.i18n.I18nProperties;
import mx.quest.runway.mail.PlatformMailer;
import mx.quest.runway.plugin.PluginRuntime;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;

/** What an account's owner is told by mail about their sign-in, and when nothing is sent. */
class SignInNoticesTest {

    private static final int SOON = 5_000;

    private final PlatformMailer mailer = mock(PlatformMailer.class);
    @TempDir
    Path external;
    private SignInNotices notices;

    @BeforeEach
    void mailWorks() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        notices = new SignInNotices(mailer, new OperatorMessageSource(StorageLayout.from(props), new I18nProperties(),
                new StaticListableBeanFactory().getBeanProvider(PluginRuntime.class)));
        when(mailer.isConfigured()).thenReturn(true);
    }

    private static User ana(String email) {
        return new User("ana-id", "ana", "x", "Ana", email, true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of());
    }

    @Test
    void everyNoticeNamesTheAccountAndTheConsoleInBothLanguages() throws Exception {
        Set<String> subjects = new HashSet<>();
        for (Locale language : List.of(Locale.ENGLISH, Locale.forLanguageTag("es-MX"))) {
            for (SignInNotices.Kind kind : SignInNotices.Kind.values()) {
                String to = kind + "@" + language + ".example.test";
                notices.tell(ana(to), kind, "L'Atelier", language);
                ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
                ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
                verify(mailer, timeout(SOON)).send(eq(to), subject.capture(), body.capture());
                assertThat(subject.getValue()).contains("L'Atelier").doesNotContain("notice.", "{", "''");
                assertThat(body.getValue()).contains("\"ana\"", "L'Atelier").doesNotContain("notice.", "{", "''", "\\n");
                assertThat(subjects.add(subject.getValue())).as("%s in %s says something of its own", kind, language).isTrue();
            }
        }
    }

    @Test
    void withoutAnAddressOrPlatformMailNothingIsSent() throws Exception {
        notices.tell(ana(""), SignInNotices.Kind.GUESSING, "Acme", Locale.ENGLISH);
        when(mailer.isConfigured()).thenReturn(false);
        notices.tell(ana("ana@example.test"), SignInNotices.Kind.GUESSING, "Acme", Locale.ENGLISH);
        when(mailer.isConfigured()).thenReturn(true);
        notices.tell(ana("last@example.test"), SignInNotices.Kind.GUESSING, "Acme", Locale.ENGLISH);
        verify(mailer, timeout(SOON)).send(eq("last@example.test"), any(), any());
        Thread.sleep(200); // each is sent on a thread of its own: one sent wrongly may come after the last
        verify(mailer, never()).send(eq(""), any(), any());
        verify(mailer, never()).send(eq("ana@example.test"), any(), any());
    }

    /** A mail server can take a minute to answer; whoever turned their second factor off does not wait for it. */
    @Test
    void theRequestDoesNotWaitForTheMail() throws Exception {
        CompletableFuture<Thread> sender = new CompletableFuture<>();
        doAnswer(call -> sender.complete(Thread.currentThread())).when(mailer).send(any(), any(), any());
        notices.tell(ana("ana@example.test"), SignInNotices.Kind.TURNED_OFF, "Acme", Locale.ENGLISH);
        assertThat(sender.get(SOON, TimeUnit.MILLISECONDS)).isNotSameAs(Thread.currentThread());
    }
}
