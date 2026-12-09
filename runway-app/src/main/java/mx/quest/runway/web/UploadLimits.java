package mx.quest.runway.web;

import jakarta.servlet.MultipartConfigElement;
import mx.quest.runway.document.DocumentService;
import mx.quest.runway.icon.SiteIconService;
import mx.quest.runway.site.StaticFilesService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.servlet.autoconfigure.MultipartProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

/**
 * How large each kind of console upload may be, and the multipart limit that bounds them all.
 *
 * <p>Every console upload is a {@code multipart/form-data} body, parsed before the controller runs under the
 * servlet's {@code MultipartConfigElement}. Until 1.3.0 that one element was the only limit for a backup to
 * restore, a plugin package and a site template ({@code spring.servlet.multipart.max-file-size} and
 * {@code max-request-size}, 256 MB), and the per-file limits of the Static files, Documents and Icons screens were
 * constants. Each kind now has its own key:
 *
 * <table>
 *   <caption>Upload keys</caption>
 *   <tr><th>Key</th><th>Default</th></tr>
 *   <tr><td>{@value #BACKUP_KEY}</td><td>0: the multipart file limit</td></tr>
 *   <tr><td>{@value #PLUGIN_KEY}</td><td>0: the multipart file limit</td></tr>
 *   <tr><td>{@value #SITE_TEMPLATE_KEY}</td><td>0: the multipart file limit</td></tr>
 *   <tr><td>{@value StaticFilesService#MAX_FILE_BYTES_KEY}</td><td>25 MiB</td></tr>
 *   <tr><td>{@value DocumentService#MAX_DOC_BYTES_KEY}</td><td>25 MiB</td></tr>
 *   <tr><td>{@value SiteIconService#MAX_ICON_BYTES_KEY}</td><td>256 KiB</td></tr>
 * </table>
 *
 * <p><b>Following the multipart limit.</b> The three whole-archive kinds default to {@code 0}, "the multipart
 * file limit", so a server that raised only the two multipart keys (the 1.2.0 way) keeps exactly what it had.
 *
 * <p><b>The multipart limit follows the largest kind.</b> A kind's own key could never take effect above the
 * multipart limit, because the body would be refused while it was parsed, before the kind's check ran. So the
 * element this class publishes raises both multipart limits to the largest kind's limit when that is higher:
 * setting {@code runway.backups.max-upload-bytes} to 1 GiB is enough on its own, and the other kinds keep theirs,
 * checked by their controllers. Nothing here widens what an anonymous visitor may send: that is
 * {@code runway.endpoints.max-form-bytes}, enforced before any multipart parsing.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MultipartProperties.class) // also bound where Boot's multipart auto-configuration is off
public class UploadLimits {

    public static final String BACKUP_KEY = "runway.backups.max-upload-bytes";
    public static final String PLUGIN_KEY = "runway.plugins.max-upload-bytes";
    public static final String SITE_TEMPLATE_KEY = "runway.site-templates.max-upload-bytes";

    /** A multipart limit of {@code -1} means "no limit" (Servlet's own convention). */
    static final long UNLIMITED = -1;

    private static final Logger log = LoggerFactory.getLogger(UploadLimits.class);

    private final MultipartProperties multipart;
    private final long backupBytes;
    private final long pluginBytes;
    private final long siteTemplateBytes;
    private final long staticFileBytes;
    private final long documentBytes;
    private final long iconBytes;

    public UploadLimits(MultipartProperties multipart,
                        @Value("${" + BACKUP_KEY + ":0}") long backupBytes,
                        @Value("${" + PLUGIN_KEY + ":0}") long pluginBytes,
                        @Value("${" + SITE_TEMPLATE_KEY + ":0}") long siteTemplateBytes,
                        @Value("${" + StaticFilesService.MAX_FILE_BYTES_KEY + ":"
                                + StaticFilesService.DEFAULT_MAX_FILE_BYTES + "}") long staticFileBytes,
                        @Value("${" + DocumentService.MAX_DOC_BYTES_KEY + ":"
                                + DocumentService.DEFAULT_MAX_DOC_BYTES + "}") long documentBytes,
                        @Value("${" + SiteIconService.MAX_ICON_BYTES_KEY + ":"
                                + SiteIconService.DEFAULT_MAX_ICON_BYTES + "}") long iconBytes) {
        this.multipart = multipart;
        long followed = bytes(multipart.getMaxFileSize());
        this.backupBytes = ownOrFollowed(backupBytes, followed);
        this.pluginBytes = ownOrFollowed(pluginBytes, followed);
        this.siteTemplateBytes = ownOrFollowed(siteTemplateBytes, followed);
        this.staticFileBytes = positiveOr(staticFileBytes, StaticFilesService.DEFAULT_MAX_FILE_BYTES);
        this.documentBytes = positiveOr(documentBytes, DocumentService.DEFAULT_MAX_DOC_BYTES);
        this.iconBytes = positiveOr(iconBytes, SiteIconService.DEFAULT_MAX_ICON_BYTES);
    }

    /** The largest backup a restore (or a new site from a backup) accepts, in bytes; {@code -1} = no limit. */
    public long backupBytes() {
        return backupBytes;
    }

    /** The largest plugin package the Plugins screen installs, in bytes; {@code -1} = no limit. */
    public long pluginBytes() {
        return pluginBytes;
    }

    /** The largest site template zip the Site templates screen imports, in bytes; {@code -1} = no limit. */
    public long siteTemplateBytes() {
        return siteTemplateBytes;
    }

    /** A limit for a screen or a message: {@code 25 MB}, {@code 1.5 GB} (base 1024), or {@code no limit}. */
    public static String describe(long limit) {
        return limit < 0 ? "no limit" : mx.quest.runway.bandwidth.Bytes.human(limit).replace(".0 ", " ");
    }

    /** Whether {@code size} bytes are over {@code limit} ({@code -1} = no limit). */
    public static boolean over(long size, long limit) {
        return limit >= 0 && size > limit;
    }

    /**
     * The servlet's multipart element: Boot's own, from {@code spring.servlet.multipart.*}, with both size limits
     * raised to the largest upload kind's limit when that is higher. Replaces Boot's bean of the same type.
     */
    @Bean
    public MultipartConfigElement multipartConfigElement() {
        MultipartConfigElement boot = multipart.createMultipartConfig();
        long largest = largestKind();
        long file = atLeast(boot.getMaxFileSize(), largest);
        long request = atLeast(boot.getMaxRequestSize(), largest);
        if (file != boot.getMaxFileSize() || request != boot.getMaxRequestSize()) {
            log.info("Multipart limits raised to the largest upload kind: max file {} (was {}), max request {} (was {})",
                    file, boot.getMaxFileSize(), request, boot.getMaxRequestSize());
        }
        return new MultipartConfigElement(boot.getLocation(), file, request, boot.getFileSizeThreshold());
    }

    long largestKind() {
        long largest = 0;
        for (long kind : new long[] {backupBytes, pluginBytes, siteTemplateBytes, staticFileBytes, documentBytes,
                iconBytes}) {
            if (kind < 0) {
                return UNLIMITED;
            }
            largest = Math.max(largest, kind);
        }
        return largest;
    }

    /** {@code current} raised to {@code wanted}; {@code -1} (no limit) on either side wins. */
    static long atLeast(long current, long wanted) {
        if (current < 0 || wanted < 0) {
            return UNLIMITED;
        }
        return Math.max(current, wanted);
    }

    static long bytes(DataSize size) {
        return size == null || size.isNegative() ? UNLIMITED : size.toBytes();
    }

    private static long ownOrFollowed(long own, long followed) {
        return own > 0 ? own : followed;
    }

    private static long positiveOr(long value, long fallback) {
        return value > 0 ? value : fallback;
    }
}
