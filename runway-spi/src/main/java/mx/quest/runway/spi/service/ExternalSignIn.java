package mx.quest.runway.spi.service;

import java.util.List;
import java.util.Map;

import mx.quest.runway.spi.model.SignInProvider;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInStart;

/**
 * Sign-in through an identity provider (OpenID Connect) for a plugin's <b>own</b> accounts, such as the members of a site.
 * The host has the provider's settings and secret, talks to it and checks what it answers; the plugin learns who the person
 * is. It has nothing to do with the consoles: nobody can be signed in to one with it.
 *
 * <h2>How a plugin uses it</h2>
 * <ol>
 *   <li>Show a link per provider in {@link #providers}. The operator chooses on Settings → Single sign-on which providers
 *       a site's plugins may use; the list is empty until then.</li>
 *   <li>On a {@code GET} route of your own: {@link #begin}, put {@link SignInStart#sealedState()} in a cookie (see below) and
 *       redirect to {@link SignInStart#address()}. A form that ends there may be stopped by the site's content policy; a link
 *       is not.</li>
 *   <li>The provider sends the browser to your {@code returnUrl}, a second {@code GET} route. The host has added
 *       {@code ?sso=<provider id>} to it, so that each provider has a return address of its own. There: {@link #finish} with
 *       the cookie and the request's whole query, then <b>delete the cookie</b>, whatever the outcome.</li>
 *   <li>With {@link SignInResult.Outcome#OK}, look your member up by issuer <b>and</b> subject, and start your own session
 *       with a new id.</li>
 * </ol>
 *
 * <h2>The cookie</h2>
 * Over https: a name that starts with <b>{@code __Host-}</b>, with {@code Secure; HttpOnly; SameSite=Lax; Path=/;
 * Max-Age=600} and no {@code Domain}. Browsers let no other host set a cookie with such a name. Any other name can be set from
 * a host under the same domain, another site of this server included, and somebody could then finish their own sign-in in
 * another person's browser. Use a plain name only over http, for development, where browsers refuse {@code __Host-}. Encode
 * the value: it is about 1 KB long and has characters such as {@code +}, {@code /} and {@code =}.
 *
 * <h2>What stays the plugin's job</h2>
 * <ul>
 *   <li><b>Decide who may be a member.</b> {@link SignInResult.Outcome#OK} proves an account at the provider and nothing more,
 *       and some providers know everybody: Google proves any Google account. The rules that make console accounts do not apply
 *       here. A plugin that makes a member at the first sign-in needs a provider that knows only the right people (an
 *       application limited to the organization), or must ask somebody to approve the member.</li>
 *   <li><b>Never match a person to an existing member by name or e-mail address.</b> To link one, let the member sign in the
 *       usual way first.</li>
 *   <li>Keep the sealed state in the browser that started, nowhere shared: that is what stops somebody from finishing their
 *       own sign-in in another person's browser.</li>
 *   <li><b>Limit the attempts of one address</b> ({@code RouteRequest.clientIp()}) on both routes. Anybody can call them, each
 *       call may ask the provider, and the visitor's request waits meanwhile: {@link #begin} for up to about 10 seconds,
 *       {@link #finish} for up to about 30.</li>
 *   <li>Tell the operator which address to register at each provider: {@code <returnUrl>?sso=<provider id>}. Microsoft Entra
 *       accepts a query in a redirect address only for work or school accounts, not for personal ones.</li>
 * </ul>
 *
 * <p>Plugin-scoped, like {@link PluginSettings}: a sealed state is tied to the plugin and the site. Nothing is kept on the
 * server, so any node of a cluster can finish what another began. Thread-safe; never returns {@code null}.
 *
 * @since SPI 1.3.0
 */
public interface ExternalSignIn {

    /**
     * The providers {@code siteId}'s plugins may use now, in the operator's order; empty for an unknown site. It asks nobody:
     * a listed provider may be out of reach, or have a secret this server cannot read, and {@link #begin} then says so.
     */
    List<SignInProvider> providers(String siteId);

    /**
     * Begins a sign-in.
     *
     * @param returnUrl your route's absolute address, without a query or fragment, on one of the site's hosts or on the host of
     *                  its base URL. A site that has neither, such as a default site that only answers what no other site
     *                  does, cannot use this: the operator gives it one first. The host adds {@code ?sso=<provider id>}.
     * @throws IllegalArgumentException when {@code returnUrl} is not such an address
     * @throws IllegalStateException    when the provider is not in {@link #providers}, cannot be reached, or its secret cannot
     *                                  be read on this server. <b>Catch both and log the message</b>, which is for the
     *                                  operator and holds no secret
     * @throws java.io.UncheckedIOException when the site's own record cannot be read
     */
    SignInStart begin(String siteId, String providerId, String returnUrl);

    /**
     * Finishes it: checks that the answer belongs to this start and came back on this provider's address, asks the provider
     * who it is, and checks what it says.
     *
     * @param sealedState the cookie's value, as it came; {@code null} or anything else is {@code EXPIRED}
     * @param query       the query of the request to {@code returnUrl}, whole ({@code RouteRequest.query()}), with the
     *                    {@code sso} the host added; an answer on another provider's address is {@code EXPIRED}
     */
    SignInResult finish(String siteId, String sealedState, Map<String, List<String>> query);
}
