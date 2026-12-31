package mx.quest.runway.twofactor;

/**
 * What is asked of a console's sign-in: the platform's ({@code external/sign-in.yml}) or one site's
 * ({@code external/sites/<id>/sign-in.yml}). A missing value has its default, so an empty file means "as shipped".
 *
 * @param twoFactorRequired        whether every account of this console must have a second factor; {@code null} = no
 * @param rememberDays             for how many days a browser that gave a code is not asked again; 0 = always asked;
 *                                 {@code null} = {@link #DEFAULT_REMEMBER_DAYS}
 * @param twoFactorRequiredOnSites the platform's only: whether every site's accounts must have one, whatever the site
 *                                 says; {@code null} = up to each site
 */
public record SignInSettings(Boolean twoFactorRequired, Integer rememberDays, Boolean twoFactorRequiredOnSites) {

    public static final int DEFAULT_REMEMBER_DAYS = 30;
    public static final int MAX_REMEMBER_DAYS = 365;

    /** What a console without the file has. */
    public static final SignInSettings NONE = new SignInSettings(null, null, null);

    /** What applies while the file cannot be read: the strict side, which locks nobody out. */
    static final SignInSettings STRICT = new SignInSettings(true, 0, true);

    public boolean required() {
        return Boolean.TRUE.equals(twoFactorRequired);
    }

    public boolean requiredOnSites() {
        return Boolean.TRUE.equals(twoFactorRequiredOnSites);
    }

    /** The days in force, within 0 and {@link #MAX_REMEMBER_DAYS} whatever the file says. */
    public int days() {
        return rememberDays == null ? DEFAULT_REMEMBER_DAYS : Math.clamp(rememberDays, 0, MAX_REMEMBER_DAYS);
    }
}
