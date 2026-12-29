package mx.quest.runway.ops.pages;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.content.PathOwnership;
import mx.quest.runway.editorial.EditorialService;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.pages.PageResults.PageDetail;
import mx.quest.runway.ops.pages.PageResults.PageSummary;
import mx.quest.runway.ops.pages.PageResults.Saved;
import mx.quest.runway.page.MasterTemplates;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageAuthoringValidator;
import mx.quest.runway.page.PageReseedService;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.page.PageWriteService;
import mx.quest.runway.page.ScratchUnavailableException;
import mx.quest.runway.quality.PageQualityService;
import mx.quest.runway.quality.PathAdvisories;
import mx.quest.runway.quality.QualityGate;
import mx.quest.runway.quality.QualityReport;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.site.EditorialLevel;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Finding;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.DraftRenderer;
import mx.quest.runway.web.TemplateCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The page and review operations over real page files, with a renderer that answers a page's own HTML and one check
 * that finds an error in any page saying {@code BAD}: what a call reads and what it renders belong together whatever
 * other callers do meanwhile, no page is locked while templates run, and a dry run foretells what the call then does.
 */
class PageOperationsTest {

    private static final String SITE = "acme";

    @TempDir
    Path external;
    private Path templates;
    private SiteStore sites;
    private PageStore pages;
    private PageWriteService writer;
    private SiteLogService siteLog;
    private PageOperations operations;
    private PageReviewOperations reviews;
    private AuthorizationService authorization;
    private final List<String> renderedUnderLock = new ArrayList<>();
    private Runnable duringRender = () -> { };

    private final Caller editor = caller("editor");
    private final Caller chief = caller("chief");

    @BeforeEach
    void setUp() throws IOException {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        sites = new SiteStore(layout, yaml);
        level(EditorialLevel.ADVISORY);
        pages = new PageStore(layout, yaml);
        siteLog = mock(SiteLogService.class);
        writer = spy(new PageWriteService(layout, yaml, pages, mock(TemplateCacheService.class),
                new PageAuthoringValidator(sites, pages), null, siteLog));
        templates = layout.siteDir(SITE).resolve("templates");
        Files.createDirectories(templates);
        Files.writeString(templates.resolve("_master.html"), "<html><head></head><body></body></html>");

        DraftRenderer renderer = mock(DraftRenderer.class);
        when(renderer.render(any(), any(), any(), anyString())).thenAnswer(call -> {
            Page page = call.getArgument(1);
            if (writer.isPageLockHeldByCurrentThread(SITE, "news")) {
                renderedUnderLock.add(page.slug());
            }
            Runnable now = duringRender;
            duringRender = () -> { };
            now.run();
            return writer.readBody(SITE, page.slug()).orElseThrow();
        });
        PageQualityService quality = mock(PageQualityService.class);
        when(quality.inspect(any(), any(), any(), anyString())).thenAnswer(call -> {
            String html = call.getArgument(3);
            return QualityReport.of(html.contains("BAD") ? List.of(Finding.error("bad", html))
                    : List.of(Finding.info("seen", html)));
        });
        QualityGate gate = new QualityGate(writer, renderer, quality);
        EditorialService editorial = new EditorialService(pages, writer, gate, siteLog);
        PathAdvisories advisories = mock(PathAdvisories.class);
        when(advisories.of(any(), any())).thenReturn(List.of());
        authorization = mock(AuthorizationService.class);
        Set<Permission> all = Set.of(Permissions.EDIT_PAGES, Permissions.DISABLE_PAGES, Permissions.APPROVE_PAGES);
        when(authorization.mayAccess(any(), any(), eq(SITE))).thenAnswer(call -> {
            RunwayUserDetails user = call.getArgument(0);
            Permission key = call.getArgument(1);
            return all.contains(key) && (user.getUsername().equals("chief") || !key.equals(Permissions.APPROVE_PAGES));
        });
        OperationGuard guard = new OperationGuard(authorization);
        MasterTemplates masters = new MasterTemplates(layout);
        operations = new PageOperations(guard, sites, pages, writer, editorial, new PageReseedService(masters), masters,
                gate, advisories, mock(PathOwnership.class));
        reviews = new PageReviewOperations(guard, operations, writer, editorial);
        writer.save(SITE, page("news", false), "<p>first</p>", null);
    }

    private static Caller caller(String name) {
        return Caller.person(new RunwayUserDetails(new User("acme-" + name, name, "x", name, "", true, false,
                Realm.TENANT, Set.of(Roles.OPERATOR), List.of())), SITE);
    }

    private void level(EditorialLevel level) throws IOException {
        sites.save(new Site(SITE, "Acme", List.of("acme.test"), Locale.ENGLISH,
                List.of(Locale.ENGLISH, Locale.forLanguageTag("es")), null, SiteStatus.ACTIVE).withEditorial(level));
    }

    private static Page page(String slug, boolean draft) {
        return new Page(slug, "/" + slug, Map.of(), List.of(), Map.of("en", "News"), Map.of(), "", "_master", draft,
                false, null, null);
    }

    /** A change of the HTML alone. */
    private static PageEdit html(String html) {
        return edit(Patch.keep(), Patch.keep(), Patch.of(html));
    }

    private static PageEdit edit(Patch<List<String>> locales, Patch<Map<String, String>> title, Patch<String> html) {
        return new PageEdit(Patch.keep(), Patch.keep(), locales, title, Patch.keep(), Patch.keep(), Patch.keep(),
                Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(),
                Patch.keep(), html, Patch.keep());
    }

    private Saved edit(Caller caller, String html, Mode mode) {
        return operations.edit(caller, SITE, "news", html(html), fingerprint(), mode);
    }

    private String fingerprint() {
        return writer.pending().fingerprint(SITE, "news");
    }

    private static String seen(PageDetail page) {
        return page.findings().get(0).message();
    }

    // --- one page, many callers -----------------------------------------------------------------------

    @Test
    void noPageIsLockedWhileItsTemplatesRun() throws IOException {
        operations.get(editor, SITE, "news");
        operations.preview(editor, SITE, "news", "<p>try</p>", null, null);
        operations.create(editor, SITE, "other", null, null, null, Mode.DRY_RUN);
        edit(editor, "<p>second</p>", Mode.DRY_RUN);
        edit(editor, "<p>second</p>", Mode.APPLY);
        operations.reseedAndRead(editor, SITE, "news");
        level(EditorialLevel.REVIEWED);
        edit(chief, "<p>third</p>", Mode.DRY_RUN);
        edit(editor, "<p>third</p>", Mode.APPLY);
        operations.get(editor, SITE, "news");
        reviews.get(chief, SITE, "news");
        reviews.approve(chief, SITE, "news", fingerprint(), Mode.DRY_RUN);
        operations.unpublish(editor, SITE, "news", Mode.APPLY);
        operations.publish(chief, SITE, "news", Mode.DRY_RUN);
        assertThat(renderedUnderLock).isEmpty();

        // The one exception: what is about to be published is checked in the hold that publishes it.
        reviews.approve(chief, SITE, "news", fingerprint(), Mode.APPLY);
        assertThat(renderedUnderLock).as("the test sees a render under the lock").isNotEmpty();
    }

    @Test
    void whatIsReadIsWhatIsCheckedWhenSomebodySavesMeanwhile() {
        String read = fingerprint();
        duringRender = () -> writer.save(SITE, page("news", false), "<p>BAD theirs</p>", null);
        PageDetail answer = operations.get(editor, SITE, "news");
        assertThat(answer.html()).isEqualTo("<p>first</p>");
        assertThat(answer.fingerprint()).isEqualTo(read).isNotEqualTo(fingerprint());
        assertThat(seen(answer)).as("the findings are of the HTML beside them").isEqualTo("<p>first</p>");
    }

    @Test
    void anEditAnswersWithItsOwnResultWhenSomebodySavesRightAfter() {
        duringRender = () -> writer.save(SITE, page("news", false), "<p>theirs</p>", null);
        Saved mine = edit(editor, "<p>mine</p>", Mode.APPLY);
        assertThat(mine.page().html()).isEqualTo("<p>mine</p>");
        assertThat(seen(mine.page())).isEqualTo("<p>mine</p>");
        assertThatThrownBy(() -> operations.edit(editor, SITE, "news", html("<p>more</p>"), mine.page().fingerprint(),
                Mode.APPLY)).as("the next edit with that answer does not undo theirs")
                .isInstanceOfSatisfying(OperationException.class, e -> assertThat(e.code()).isEqualTo("page.changed"));
    }

    // --- a server that cannot write -------------------------------------------------------------------

    @Test
    void aFullDiskIsNoErrorOfThePage() throws IOException {
        level(EditorialLevel.REVIEWED);
        edit(editor, "<p>second</p>", Mode.APPLY);
        doThrow(new ScratchUnavailableException("x", new IOException("No space left on device")))
                .when(writer).writeScratch(anyString(), any(), anyString(), any());
        String at = fingerprint();
        for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call
                : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                () -> operations.preview(editor, SITE, "news", "<p>x</p>", null, null),
                () -> operations.edit(editor, SITE, "news", html("<p>x</p>"), at, Mode.DRY_RUN),
                () -> reviews.approve(chief, SITE, "news", at, Mode.DRY_RUN),
                () -> reviews.approve(chief, SITE, "news", at, Mode.APPLY))) {
            assertThatThrownBy(call).isInstanceOfSatisfying(OperationException.class, e -> {
                assertThat(e.code()).isEqualTo("storage.unavailable");
                assertThat(e.kind().status()).isEqualTo(503);
                assertThat(e.getMessage()).doesNotContain("No space left");
            });
        }
        verify(siteLog, never()).auditNow(anyString(), anyString(), eq("page.quality.blocked"), anyString());

        // Reading may be all that works, so it does: the content, with a word about the checks.
        assertThat(operations.get(editor, SITE, "news").html()).isEqualTo("<p>second</p>");
        assertThat(operations.get(editor, SITE, "news").findings()).extracting("code")
                .containsExactly("checksUnavailable");
        assertThat(reviews.get(chief, SITE, "news").findings()).extracting("code").containsExactly("checksUnavailable");

        Saved saved = operations.edit(editor, SITE, "news", html("<p>third</p>"), at, Mode.APPLY);
        assertThat(saved.outcome()).as("what was written is not reported as failed").isEqualTo("saved-as-revision");
        assertThat(saved.page().findings()).extracting("code").containsExactly("checksUnavailable");
        assertThat(writer.pending().revision(SITE, "news").orElseThrow().html()).isEqualTo("<p>third</p>");
    }

    // --- a dry run foretells the call -----------------------------------------------------------------

    @Test
    void theDryRunOfAnEditAnswersWhatTheEditThenAnswers() throws IOException {
        for (EditorialLevel level : EnumSet.allOf(EditorialLevel.class)) {
            for (Caller caller : List.of(editor, chief)) {
                level(level);
                for (int round = 1; round <= 2; round++) { // the second on what the first left, a revision or the page
                    String html = "<p>" + level + caller.auditActor() + round + "</p>";
                    Saved dry = edit(caller, html, Mode.DRY_RUN);
                    Saved done = edit(caller, html, Mode.APPLY);
                    assertSame(dry, done, level + " " + caller.auditActor() + " " + round);
                }
            }
        }
    }

    @Test
    void anApproversEditOfAPendingChangePublishesItAndEndsItsReview() throws IOException {
        level(EditorialLevel.REVIEWED);
        operations.edit(editor, SITE, "news", edit(Patch.keep(), Patch.of(Map.of("en", "Fresh")), Patch.keep()),
                fingerprint(), Mode.APPLY);
        assertThat(pages.find(SITE, "news").orElseThrow().title()).containsEntry("en", "News");

        Saved dry = edit(chief, "<p>mine too</p>", Mode.DRY_RUN);
        assertThat(dry.outcome()).isEqualTo("saved");
        assertThat(dry.page().status()).isEqualTo("published");
        assertThat(dry.page().review()).isNull();
        assertThat(writer.pending().hasRevision(SITE, "news")).isTrue();

        assertSame(dry, edit(chief, "<p>mine too</p>", Mode.APPLY), "over a revision");
        assertThat(pages.find(SITE, "news").orElseThrow().title()).as("theirs went live with it")
                .containsEntry("en", "Fresh");
        assertThat(writer.pending().exists(SITE, "news")).isFalse();
        verify(siteLog).auditNow(SITE, "chief", "page.revision.published", "news");
    }

    @Test
    void theDryRunOfAnApprovalAnswersWhatTheApprovalThenAnswers() throws IOException {
        level(EditorialLevel.REVIEWED);
        for (boolean unpublished : new boolean[] {false, true}) {
            edit(editor, "<p>change " + unpublished + "</p>", Mode.APPLY);
            if (unpublished) {
                operations.unpublish(editor, SITE, "news", Mode.APPLY);
            }
            PageSummary dry = reviews.approve(chief, SITE, "news", fingerprint(), Mode.DRY_RUN);
            assertThat(dry.status()).isEqualTo(unpublished ? "draft" : "published");
            assertThat(reviews.approve(chief, SITE, "news", fingerprint(), Mode.APPLY)).isEqualTo(dry);
            assertThat(writer.readBody(SITE, "news")).contains("<p>change " + unpublished + "</p>");
        }
        operations.submit(editor, SITE, "news");
        PageSummary first = reviews.approve(chief, SITE, "news", fingerprint(), Mode.DRY_RUN);
        assertThat(first.status()).isEqualTo("published");
        assertThat(reviews.approve(chief, SITE, "news", fingerprint(), Mode.APPLY)).isEqualTo(first);
    }

    @Test
    void theDryRunOfARenameOrAVisibilityChangeAnswersWhatTheCallThenAnswers() {
        for (Mode mode : List.of(Mode.DRY_RUN, Mode.APPLY)) {
            assertThat(operations.unpublish(chief, SITE, "news", mode).status()).isEqualTo("draft");
        }
        for (Mode mode : List.of(Mode.DRY_RUN, Mode.APPLY)) {
            assertThat(operations.publish(chief, SITE, "news", mode).status()).isEqualTo("published");
        }
        PageSummary dry = operations.rename(chief, SITE, "news", "press", Mode.DRY_RUN);
        assertThat(dry.path()).isEqualTo("/press");
        assertThat(pages.find(SITE, "news")).isPresent();
        assertThat(operations.rename(chief, SITE, "news", "press", Mode.APPLY)).isEqualTo(dry);

        writer.save(SITE, new Page("team", "/company", Map.of(), List.of(), Map.of(), Map.of(), "", "_master", false,
                false, null, null), "<p>team</p>", null);
        for (Mode mode : List.of(Mode.DRY_RUN, Mode.APPLY)) {
            assertThatThrownBy(() -> operations.rename(chief, SITE, "press", "company", mode)).as(mode.toString())
                    .isInstanceOfSatisfying(OperationException.class,
                            e -> assertThat(e.code()).isEqualTo("page.path-collision"));
        }
        verify(siteLog, never()).auditNow(eq(SITE), anyString(), eq("page.deleted"), startsWith("press"));
    }

    @Test
    void aBlockedEditIsBlockedInBothModesAndOnlyTheRealOneIsWrittenDown() throws IOException {
        level(EditorialLevel.ENFORCED);
        assertThatThrownBy(() -> edit(editor, "<p>BAD</p>", Mode.DRY_RUN)).isInstanceOf(PageBlockedException.class);
        verify(siteLog, never()).auditNow(eq(SITE), anyString(), eq("page.quality.blocked"), anyString());
        assertThatThrownBy(() -> edit(editor, "<p>BAD</p>", Mode.APPLY)).isInstanceOf(PageBlockedException.class);
        verify(siteLog).auditNow(SITE, "editor", "page.quality.blocked", "news save: bad");
    }

    /** Everything a caller goes by is the same; only the fingerprint, and when a review began, cannot be foretold. */
    private static void assertSame(Saved dry, Saved done, String as) {
        assertThat(dry.outcome()).as(as).isEqualTo(done.outcome());
        assertThat(dry.page().fingerprint()).as(as).isNull();
        assertThat(dry.page()).as(as).usingRecursiveComparison().ignoringFields("fingerprint")
                .withEqualsForType((a, b) -> true, Instant.class).isEqualTo(done.page());
    }

    // --- one render per language, not one write -------------------------------------------------------

    @Test
    void aPageInTwoLanguagesIsWrittenOnceToBeChecked() throws IOException {
        level(EditorialLevel.ENFORCED);
        operations.edit(editor, SITE, "news", edit(Patch.of(List.of("en", "es")), Patch.keep(), Patch.keep()),
                fingerprint(), Mode.DRY_RUN);
        verify(writer).writeScratch(eq(SITE), any(), anyString(), any());
    }
}
