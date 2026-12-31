package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/**
 * A form of a rendered page as a browser would send it: the fields that belong to it, also those tied to it by a
 * {@code form} attribute (which means the <b>first</b> element with that id), with what they hold. A test that posts this
 * notices a renamed field, a lost attribute or a value the page does not show, which one that types the parameters cannot.
 */
public final class RenderedForm {

    private final Element form;
    private final MultiValueMap<String, String> fields = new LinkedMultiValueMap<>();

    private RenderedForm(Element form) {
        this.form = form;
        for (Element control : form.ownerDocument().select("input,select,textarea")) {
            if (owner(control) == form && !control.hasAttr("disabled") && !control.attr("name").isEmpty()) {
                read(control);
            }
        }
    }

    /** The one form that {@code css} selects. */
    public static RenderedForm of(Document page, String css) {
        List<Element> found = page.select(css);
        assertThat(found).as("forms that match " + css).hasSize(1);
        return new RenderedForm(found.getFirst());
    }

    /** The form that a button belongs to. */
    public static RenderedForm ofButton(Element button) {
        Element form = owner(button);
        assertThat(form).as("the form of " + button).isNotNull();
        return new RenderedForm(form);
    }

    private static Element owner(Element control) {
        return control.hasAttr("form") ? control.ownerDocument().getElementById(control.attr("form"))
                : control.closest("form");
    }

    private void read(Element control) {
        String name = control.attr("name");
        switch (control.normalName()) {
            case "select" -> {
                Element chosen = control.selectFirst("option[selected]");
                chosen = chosen == null ? control.selectFirst("option") : chosen;
                if (chosen != null) {
                    fields.add(name, chosen.val());
                }
            }
            case "textarea" -> fields.add(name, control.text());
            default -> {
                String type = control.attr("type");
                if (!List.of("checkbox", "radio").contains(type) || control.hasAttr("checked")) {
                    fields.add(name, control.val());
                }
            }
        }
    }

    /** Whether the page has a field with this name in the form, sent or not. */
    private void requireField(String name) {
        assertThat(form.ownerDocument().select("[name=" + name + "]")).as("a field '" + name + "' in the form")
                .anyMatch(control -> owner(control) == form);
    }

    public RenderedForm type(String name, String value) {
        requireField(name);
        fields.set(name, value);
        return this;
    }

    public RenderedForm tick(String name) {
        return type(name, form.ownerDocument().select("[name=" + name + "]").stream()
                .filter(control -> owner(control) == form).findFirst().map(Element::val).orElseThrow());
    }

    public RenderedForm untick(String name) {
        requireField(name);
        fields.remove(name);
        return this;
    }

    public String value(String name) {
        return fields.getFirst(name);
    }

    /** The request the browser would send, with the page's own CSRF token. */
    public MockHttpServletRequestBuilder send() {
        String action = form.attr("action");
        int fragment = action.indexOf('#');
        action = fragment < 0 ? action : action.substring(0, fragment);
        return ("get".equalsIgnoreCase(form.attr("method")) ? MockMvcRequestBuilders.get(action)
                : MockMvcRequestBuilders.post(action)).params(fields);
    }
}
