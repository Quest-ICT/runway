package mx.quest.runway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.MultipartConfigElement;
import org.junit.jupiter.api.Test;
import org.springframework.boot.servlet.autoconfigure.MultipartProperties;
import org.springframework.util.unit.DataSize;

class UploadLimitsTest {

    private static final long MB = 1024L * 1024;

    private static MultipartProperties multipart(String file, String request) {
        MultipartProperties props = new MultipartProperties();
        props.setMaxFileSize(DataSize.parse(file));
        props.setMaxRequestSize(DataSize.parse(request));
        return props;
    }

    /** Unset, a whole-archive kind takes the multipart file limit: what 1.2.0 did. */
    @Test
    void theArchiveKindsFollowTheMultipartLimitByDefault() {
        UploadLimits limits = new UploadLimits(multipart("256MB", "256MB"), 0, 0, 0, 0, 0, 0);
        assertEquals(256 * MB, limits.backupBytes());
        assertEquals(256 * MB, limits.pluginBytes());
        assertEquals(256 * MB, limits.siteTemplateBytes());
        MultipartConfigElement element = limits.multipartConfigElement();
        assertEquals(256 * MB, element.getMaxFileSize());
        assertEquals(256 * MB, element.getMaxRequestSize());
    }

    /** Raising only the multipart keys (the 1.2.0 advice) still raises every archive kind after an upgrade. */
    @Test
    void raisingTheMultipartKeysAloneRaisesTheArchiveKinds() {
        UploadLimits limits = new UploadLimits(multipart("1GB", "1GB"), 0, 0, 0, 0, 0, 0);
        assertEquals(1024 * MB, limits.backupBytes());
        assertEquals(1024 * MB, limits.pluginBytes());
        assertEquals(1024 * MB, limits.multipartConfigElement().getMaxFileSize());
    }

    /** One kind's own key is enough: the multipart limits rise to it, and the other kinds keep theirs. */
    @Test
    void aKindsOwnLimitRaisesTheMultipartLimitAndLeavesTheOthers() {
        UploadLimits limits = new UploadLimits(multipart("256MB", "256MB"), 1024 * MB, 0, 0, 0, 0, 0);
        assertEquals(1024 * MB, limits.backupBytes());
        assertEquals(256 * MB, limits.pluginBytes(), "the plugin kind still follows the configured 256MB");
        MultipartConfigElement element = limits.multipartConfigElement();
        assertEquals(1024 * MB, element.getMaxFileSize());
        assertEquals(1024 * MB, element.getMaxRequestSize());
    }

    /** A kind's own limit below the multipart limit lowers that kind only, and never lowers the multipart limit. */
    @Test
    void aLowerOwnLimitCapsOnlyItsKind() {
        UploadLimits limits = new UploadLimits(multipart("256MB", "256MB"), 0, 10 * MB, 0, 0, 0, 0);
        assertEquals(10 * MB, limits.pluginBytes());
        assertEquals(256 * MB, limits.backupBytes());
        assertEquals(256 * MB, limits.multipartConfigElement().getMaxFileSize());
        assertTrue(UploadLimits.over(10 * MB + 1, limits.pluginBytes()));
        assertFalse(UploadLimits.over(10 * MB, limits.pluginBytes()));
    }

    /** A per-file kind set above the multipart limit raises it too, or the screen's limit would be a lie. */
    @Test
    void aPerFileKindAboveTheMultipartLimitRaisesIt() {
        UploadLimits limits = new UploadLimits(multipart("256MB", "300MB"), 0, 0, 0, 512 * MB, 0, 0);
        MultipartConfigElement element = limits.multipartConfigElement();
        assertEquals(512 * MB, element.getMaxFileSize());
        assertEquals(512 * MB, element.getMaxRequestSize());
    }

    /** A multipart limit of -1 (no limit) stays unlimited, and the archive kinds follow it. */
    @Test
    void anUnlimitedMultipartLimitStaysUnlimited() {
        UploadLimits limits = new UploadLimits(multipart("-1B", "-1B"), 0, 0, 0, 0, 0, 0);
        assertEquals(-1, limits.backupBytes());
        assertFalse(UploadLimits.over(Long.MAX_VALUE, limits.backupBytes()));
        assertEquals(-1, limits.multipartConfigElement().getMaxFileSize());
        assertEquals(-1, limits.multipartConfigElement().getMaxRequestSize());
        assertEquals("no limit", UploadLimits.describe(-1));
    }

    @Test
    void describesALimitWithoutATrailingZero() {
        assertEquals("25 MB", UploadLimits.describe(25 * MB));
        assertEquals("256 KB", UploadLimits.describe(256 * 1024));
        assertEquals("1.5 GB", UploadLimits.describe(1536 * MB));
    }
}
