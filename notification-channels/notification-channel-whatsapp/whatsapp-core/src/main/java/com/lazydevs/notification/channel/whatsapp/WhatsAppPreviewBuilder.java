package com.lazydevs.notification.channel.whatsapp;

import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.ButtonType;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.HeaderFormat;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.ButtonPreview;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.Definition;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.Part;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.Segment;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.VariableCheck;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.VariableChecks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds a {@link WhatsAppTemplatePreview}: binding variable {@code i} (from 0) fills
 * placeholder {@code {{i+1}}} of its part, as the send path does.
 */
final class WhatsAppPreviewBuilder {

    /** A placeholder: {@code {{1}}}, or a named one such as {@code {{first_name}}}. */
    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*(\\w+)\\s*}}");

    static final String HEADER = "header";
    static final String BODY = "body";
    static final String BUTTON = "button";
    private static final String URL_SUB_TYPE = "url";

    private WhatsAppPreviewBuilder() {
    }

    static WhatsAppTemplatePreview build(WhatsAppTemplateBinding binding, WhatsAppTemplateLookup lookup,
                                         Map<String, ?> model) {
        Map<String, ?> values = model == null ? Map.of() : model;
        if (!lookup.isFound()) {
            return new WhatsAppTemplatePreview(StoreBackedWhatsAppTemplateRegistry.CHANNEL, binding.name(),
                    binding.language(), lookup.outcome(), lookup.message(), null, null, null, null, List.of(), null);
        }
        WhatsAppTemplateDefinition definition = lookup.definition();
        Part header = header(definition.header(), binding.header(), values);
        Part body = definition.body() == null ? null : part(null, definition.body(), binding.body(), values);
        Part footer = definition.footer() == null ? null : part(null, definition.footer(), List.of(), values);
        List<ButtonPreview> buttons = new ArrayList<>();
        for (int i = 0; i < definition.buttons().size(); i++) {
            buttons.add(button(i, definition.buttons().get(i), binding, values));
        }
        VariableCheck headerCheck = check(HEADER, null,
                definition.header() == null ? null : definition.header().text(), binding.header());
        VariableCheck bodyCheck = check(BODY, null, definition.body(), binding.body());
        List<VariableCheck> buttonChecks = buttonChecks(definition, binding);
        boolean ok = headerCheck.ok() && bodyCheck.ok() && buttonChecks.stream().allMatch(VariableCheck::ok);
        Definition state = new Definition(definition.status(), definition.category(), definition.qualityRating(),
                definition.reason(), definition.fetchedAt());
        return new WhatsAppTemplatePreview(StoreBackedWhatsAppTemplateRegistry.CHANNEL, binding.name(),
                binding.language(), lookup.outcome(), null, state, header, body, footer, buttons,
                new VariableChecks(ok, headerCheck, bodyCheck, buttonChecks));
    }

    private static Part header(WhatsAppTemplateDefinition.Header header, List<String> variables, Map<String, ?> values) {
        if (header == null) {
            return null;
        }
        if (header.format() != HeaderFormat.TEXT || header.text() == null) {
            return new Part(header.format().name(), null, null, List.of());
        }
        return part(header.format().name(), header.text(), variables, values);
    }

    private static Part part(String format, String raw, List<String> variables, Map<String, ?> values) {
        List<Segment> segments = segments(raw, variables, values);
        StringBuilder rendered = new StringBuilder();
        segments.forEach(segment -> rendered.append(segment.text()));
        return new Part(format, raw, rendered.toString(), segments);
    }

    /** {@code raw} cut into text and placeholders; placeholder {@code {{n}}} takes {@code variables[n-1]}. */
    static List<Segment> segments(String raw, List<String> variables, Map<String, ?> values) {
        List<Segment> segments = new ArrayList<>();
        Matcher matcher = PLACEHOLDER.matcher(raw);
        int at = 0;
        while (matcher.find()) {
            if (matcher.start() > at) {
                segments.add(text(raw.substring(at, matcher.start())));
            }
            Integer index = position(matcher.group(1));
            String key = index != null && index >= 1 && index <= variables.size() ? variables.get(index - 1) : null;
            segments.add(variable(matcher.group(), index, key, values));
            at = matcher.end();
        }
        if (at < raw.length()) {
            segments.add(text(raw.substring(at)));
        }
        return segments;
    }

    private static ButtonPreview button(int index, WhatsAppTemplateDefinition.Button button,
                                        WhatsAppTemplateBinding binding, Map<String, ?> values) {
        boolean url = button.type() == ButtonType.URL && button.url() != null;
        // Only a url binding fills a URL button's suffix, as on the send path; other types send their own parameter.
        String variable = bindingButtons(binding, index).stream()
                .filter(b -> !url || URL_SUB_TYPE.equals(b.subType()))
                .findFirst().map(WhatsAppTemplateBinding.Button::variable).orElse(null);
        String value = variable == null ? null : value(values, variable);
        if (!url) {
            return new ButtonPreview(index, button.type(), button.text(), null, null, button.phoneNumber(),
                    variable, value, List.of());
        }
        // A URL button has at most one dynamic suffix, {{1}}, filled by the button's variable.
        List<Segment> urlSegments = segments(button.url(), variable == null ? List.of() : List.of(variable), values);
        StringBuilder resolved = new StringBuilder();
        urlSegments.forEach(segment -> resolved.append(segment.text()));
        return new ButtonPreview(index, button.type(), button.text(), button.url(), resolved.toString(), null,
                variable, value, urlSegments);
    }

    private static List<VariableCheck> buttonChecks(WhatsAppTemplateDefinition definition,
                                                    WhatsAppTemplateBinding binding) {
        List<WhatsAppTemplateDefinition.Button> buttons = definition.buttons();
        Set<Integer> indexes = new TreeSet<>();
        for (int i = 0; i < buttons.size(); i++) {
            if (buttons.get(i).type() == ButtonType.URL) {
                indexes.add(i);
            }
        }
        binding.buttons().stream()
                .filter(b -> b.index() >= buttons.size() || URL_SUB_TYPE.equals(b.subType()))
                .forEach(b -> indexes.add(b.index()));
        List<VariableCheck> checks = new ArrayList<>();
        for (int index : indexes) {
            WhatsAppTemplateDefinition.Button button = index < buttons.size() ? buttons.get(index) : null;
            checks.add(button != null && button.type() == ButtonType.URL
                    ? urlButtonCheck(index, button.url(), bindingButtons(binding, index))
                    : check(BUTTON, index, null, variablesOf(bindingButtons(binding, index))));
        }
        return checks;
    }

    /** A URL button: its url bindings against the suffix; a binding of another type there is unused. */
    private static VariableCheck urlButtonCheck(int index, String url, List<WhatsAppTemplateBinding.Button> bound) {
        List<String> urlVariables = variablesOf(bound.stream().filter(b -> URL_SUB_TYPE.equals(b.subType())).toList());
        List<String> otherVariables = variablesOf(bound.stream().filter(b -> !URL_SUB_TYPE.equals(b.subType()))
                .toList());
        VariableCheck check = check(BUTTON, index, url, urlVariables);
        if (otherVariables.isEmpty()) {
            return check;
        }
        List<String> unused = new ArrayList<>(check.unused());
        unused.addAll(otherVariables);
        return new VariableCheck(BUTTON, index, check.bound() + otherVariables.size(), check.expected(), false,
                check.missing(), unused);
    }

    /**
     * {@code variables} against the placeholders of {@code raw}: a placeholder at a position past
     * the variables, or a named one, is missing; a variable at a position without a placeholder is
     * unused.
     */
    private static VariableCheck check(String part, Integer buttonIndex, String raw, List<String> variables) {
        Map<String, Integer> placeholders = placeholders(raw);
        List<String> missing = placeholders.entrySet().stream()
                .filter(e -> e.getValue() == null || e.getValue() < 1 || e.getValue() > variables.size())
                .map(Map.Entry::getKey)
                .toList();
        List<String> unused = new ArrayList<>();
        for (int i = 0; i < variables.size(); i++) {
            if (!placeholders.containsValue(i + 1)) {
                unused.add(variables.get(i));
            }
        }
        return new VariableCheck(part, buttonIndex, variables.size(), placeholders.size(),
                missing.isEmpty() && unused.isEmpty(), missing, unused);
    }

    /** Distinct placeholders of {@code raw} in order, {@code {{1}}} normalised, with their position ({@code null} if named). */
    private static Map<String, Integer> placeholders(String raw) {
        Map<String, Integer> placeholders = new LinkedHashMap<>();
        if (raw == null) {
            return placeholders;
        }
        Matcher matcher = PLACEHOLDER.matcher(raw);
        while (matcher.find()) {
            Integer position = position(matcher.group(1));
            placeholders.putIfAbsent(position != null ? "{{" + position + "}}" : matcher.group(), position);
        }
        return placeholders;
    }

    private static List<String> variablesOf(List<WhatsAppTemplateBinding.Button> buttons) {
        return buttons.stream().map(WhatsAppTemplateBinding.Button::variable).toList();
    }

    private static List<WhatsAppTemplateBinding.Button> bindingButtons(WhatsAppTemplateBinding binding, int index) {
        return binding.buttons().stream().filter(b -> b.index() == index).toList();
    }

    private static Segment text(String text) {
        return new Segment(Segment.TYPE_TEXT, text, null, null, null, null);
    }

    private static Segment variable(String placeholder, Integer index, String key, Map<String, ?> values) {
        String value = key == null ? null : value(values, key);
        String shown = value == null || value.isEmpty() ? placeholder : value;
        return new Segment(Segment.TYPE_VARIABLE, shown, index, placeholder, key, value);
    }

    private static String value(Map<String, ?> values, String key) {
        Object value = values.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /** The position of a positional placeholder name such as {@code 1}, or {@code null} for a named one. */
    private static Integer position(String name) {
        if (name.isEmpty() || name.length() > 3 || !name.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return null;
        }
        try {
            return Integer.valueOf(name);
        } catch (NumberFormatException _) {
            return null;
        }
    }
}
