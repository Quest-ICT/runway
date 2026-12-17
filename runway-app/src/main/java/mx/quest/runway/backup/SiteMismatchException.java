package mx.quest.runway.backup;

import java.io.IOException;

/**
 * A restore refused because the archive belongs to another site: restoring it would leave
 * the target holding another site's identity. Thrown before the live site is touched. Bringing another site's archive
 * in is what creating a site from a backup is for.
 */
public class SiteMismatchException extends IOException {

    private static final long serialVersionUID = 1L;

    private final String targetSiteId;
    private final String archiveSiteId;

    public SiteMismatchException(String targetSiteId, String archiveSiteId) {
        super("this backup is of site '" + archiveSiteId + "', not '" + targetSiteId + "'");
        this.targetSiteId = targetSiteId;
        this.archiveSiteId = archiveSiteId;
    }

    public String targetSiteId() {
        return targetSiteId;
    }

    public String archiveSiteId() {
        return archiveSiteId;
    }
}
