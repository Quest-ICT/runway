/**
 * Test doubles for the SPI service tier, for plugin unit tests ({@code test} scope). A plugin that migrates off
 * host classes tests against these instead of building real kernel objects.
 *
 * <p>It holds a fake for every service of the SPI:
 * {@link mx.quest.runway.spi.testkit.FakePluginSettings} (0.4.0), {@link mx.quest.runway.spi.testkit.TempDirSiteFiles}
 * (the per-site files over a temporary folder, with the kernel's real path-confinement rules),
 * {@link mx.quest.runway.spi.testkit.FakeSiteServices} (sites, request context, access check, messages and starter
 * pages, 0.5.0), {@link mx.quest.runway.spi.testkit.FakeContentCatalog} (the content surface, 0.6.0) and
 * {@link mx.quest.runway.spi.testkit.EventDispatch} (delivers change events to a plugin's listeners in the kernel's
 * phase order, and is the plugin's {@code ContentChanges}, 0.6.0),
 * {@link mx.quest.runway.spi.testkit.FakeCodes} ({@code SecondFactor} and {@code OneTimeCodes}, 1.3.0) and
 * {@link mx.quest.runway.spi.testkit.FakeSignIn} ({@code ExternalSignIn}, 1.3.0); {@link mx.quest.runway.spi.model.PluginInfo} is a
 * plain record a test constructs directly. Every fake applies the same input rules as the kernel implementation, so
 * a plugin that passes against the fake behaves the same against the kernel; where a fake cannot know something, such as a
 * site's hosts, its own documentation says so.
 *
 * <p>The public classes and methods here change only by additions within 1.x, like the SPI. A fake may become stricter where
 * it accepted what the kernel refuses.
 */
package mx.quest.runway.spi.testkit;
