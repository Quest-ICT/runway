package mx.quest.runway.twofactor;

import java.util.Objects;

/**
 * Whose second factor: a principal id and the file it is kept in.
 *
 * @param siteId      the site whose own user this is; {@code null} for a platform account and for a site superadmin, who
 *                    may manage several sites with one second factor
 * @param principalId the account's stable id ({@code User.principalId()})
 */
public record AccountRef(String siteId, String principalId) {

    public AccountRef {
        Objects.requireNonNull(principalId, "principalId");
    }

    /** A name for the account that no other has, also when a site's file gives a user somebody else's id. */
    public String key() {
        return (siteId == null ? "platform" : "site " + siteId) + "|" + principalId;
    }

    /** A platform account or a site superadmin. */
    public static AccountRef platform(String principalId) {
        return new AccountRef(null, principalId);
    }

    /** One of {@code siteId}'s own users. */
    public static AccountRef siteUser(String siteId, String principalId) {
        return new AccountRef(Objects.requireNonNull(siteId, "siteId"), principalId);
    }
}
