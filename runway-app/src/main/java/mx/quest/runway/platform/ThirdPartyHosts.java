package mx.quest.runway.platform;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import mx.quest.runway.platform.PlatformSettings.EmbedHost;
import mx.quest.runway.platform.PlatformSettings.ScriptHost;

/**
 * The third-party hosts of {@code platform.yml} that a Content Security Policy can take: what everything that builds a
 * policy, stamps a script or lists the hosts reads, instead of the stored entries ({@link PlatformSettingsStore#hosts}).
 *
 * <h2>Why the stored entries are checked again</h2>
 * The console and the API refuse a wrong entry, but the file can be edited by hand. There a missing source would fail
 * every page of the sites that have the host, a semicolon would end the directive and begin one of its own, and
 * {@code 'unsafe-inline'} as a script source would let every inline script run. A wrong entry is left out, one line of
 * the log says which and why, and the file keeps it: dropping it there would delete the operator's text on the next save
 * of an unrelated screen.
 *
 * @param embeds   the embed hosts, in the operator's order, each with only the directives an embed host may join
 * @param scripts  the script hosts, in the operator's order
 * @param assigned site id to its script hosts, in that order; only sites that have any
 */
public record ThirdPartyHosts(List<EmbedHost> embeds, List<ScriptHost> scripts,
                              Map<String, List<ScriptHost>> assigned) {

    /**
     * One host a policy can name: with or without a scheme, a leading {@code *.}, a port and a path. Wider than what the
     * console accepts ({@link EmbedHostService}), because a source written by hand in this form has always worked; still
     * one host, so no keyword, no lone {@code *} or scheme, and nothing that could end the directive.
     */
    private static final Pattern EMBED_SOURCE = Pattern.compile("(?i)(?:(?:https?|wss?)://)?(?:\\*\\.)?[a-z0-9]"
            + "[a-z0-9_-]*(?:\\.[a-z0-9_-]+)*(?::(?:[0-9]{1,5}|\\*))?(?:/[a-z0-9._~%!$&()+=:@/-]*)?");

    /** @param problem told of each entry left out, in a sentence that names it */
    static ThirdPartyHosts of(PlatformSettings settings, Consumer<String> problem) {
        List<EmbedHost> embeds = new ArrayList<>();
        int position = 0;
        for (EmbedHost host : settings.embedHosts()) {
            position++;
            String name = name("embedHosts", position, host.id(), host.label());
            if (blank(host.id())) {
                problem.accept(name + " is ignored: it has no id");
            } else if (host.source() == null || !EMBED_SOURCE.matcher(host.source().strip()).matches()) {
                problem.accept(name + " is ignored: its source is not one host, such as "
                        + "https://www.youtube-nocookie.com");
            } else {
                List<String> joins = host.directives().stream().filter(EmbedHostService.DIRECTIVES::contains).toList();
                if (joins.size() < host.directives().size()) {
                    problem.accept(name + " joins only " + (joins.isEmpty() ? "nothing" : String.join(", ", joins))
                            + ": an embed host can join " + String.join(", ", EmbedHostService.DIRECTIVES)
                            + ", and scripts need a script host");
                }
                embeds.add(new EmbedHost(host.id(), blank(host.label()) ? host.id() : host.label(),
                        host.source().strip(), joins));
            }
        }

        Map<String, ScriptHost> scripts = new LinkedHashMap<>();
        position = 0;
        for (ScriptHost host : settings.scriptHosts()) {
            position++;
            String name = name("scriptHosts", position, host.id(), host.label());
            try {
                ScriptHost checked = ScriptHostService.validate(host.id(), blank(host.label()) ? host.id()
                        : host.label(), host.source(), host.alsoDirectives());
                if (scripts.putIfAbsent(checked.id(), checked) != null) {
                    problem.accept(name + " is ignored: another entry before it has the same id");
                }
            } catch (EmbedHostService.Invalid wrong) {
                problem.accept(name + " is ignored: " + wrong.getMessage());
            }
        }

        Map<String, List<ScriptHost>> assigned = new LinkedHashMap<>();
        Set<String> listed = new HashSet<>();
        settings.scriptHosts().forEach(host -> listed.add(key(host.id())));
        settings.siteScriptHosts().forEach((site, ids) -> {
            if (site.isBlank()) {
                problem.accept("siteScriptHosts is ignored: write a site's id, and under it the list of its script "
                        + "hosts");
                return;
            }
            Set<String> wanted = new HashSet<>();
            for (String id : ids) {
                String key = key(id);
                if (key.isEmpty() || !listed.contains(key)) { // one that is listed but wrong is reported above
                    problem.accept("siteScriptHosts: '" + id + "' of site '" + site + "' is ignored: there is no such "
                            + "script host");
                }
                wanted.add(key);
            }
            List<ScriptHost> hosts = scripts.values().stream().filter(host -> wanted.contains(host.id())).toList();
            if (!hosts.isEmpty()) {
                assigned.put(site, hosts);
            }
        });
        return new ThirdPartyHosts(List.copyOf(embeds), List.copyOf(scripts.values()), Map.copyOf(assigned));
    }

    /** An id as the console stores it, for one written by hand; empty for none. */
    static String key(String id) {
        return id == null ? "" : id.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static String name(String block, int position, String id, String label) {
        String called = blank(id) ? label : id;
        return "entry " + position + " of " + block + (blank(called) ? "" : " ('" + called + "')");
    }
}
