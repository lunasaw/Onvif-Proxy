package io.github.lunasaw.onvif.server;

import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** Explicit ConcreteSet union and equality-only source filter. No XPath evaluation. */
record EventFilter(Set<EventSource.Topic> topics, String source) {
    static final String CONCRETE = "http://www.onvif.org/ver10/tev/topicExpression/ConcreteSet";
    static final String ITEM = "http://www.onvif.org/ver10/tev/messageContentFilter/ItemFilter";
    private static final Pattern SOURCE = Pattern.compile(
        "boolean\\(\\s*//(?:tt:)?SimpleItem\\s*\\[\\s*@Name\\s*=\\s*(['\"])VideoSourceConfigurationToken\\1"
        + "\\s+and\\s+@Value\\s*=\\s*(['\"])([A-Za-z0-9_.-]{1,80})\\2\\s*]\\s*\\)");

    static EventFilter read(Element filter, Set<EventSource.Topic> available) {
        if (filter == null) return new EventFilter(available, null);
        Set<EventSource.Topic> selected = null;
        String id = null;
        for (var n = filter.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element item)) {
                if (n.getNodeType() != Node.COMMENT_NODE && !n.getTextContent().isBlank()) throw invalid();
                continue;
            }
            if (item.getElementsByTagName("*").getLength() > 0) throw invalid();
            String expression = item.getTextContent().strip();
            String dialect = item.getAttribute("Dialect");
            if (selected == null && tag(item, WSN, "TopicExpression") && (dialect.isEmpty() || CONCRETE.equals(dialect))) {
                selected = EnumSet.noneOf(EventSource.Topic.class);
                for (String part : expression.split("\\|", -1)) {
                    String path = part.strip();
                    int colon = path.indexOf(':');
                    if (colon >= 0) {
                        if (colon == 0 || !TOPIC.equals(item.lookupNamespaceURI(path.substring(0, colon)))) throw invalid();
                        path = path.substring(colon + 1);
                    }
                    boolean matched = false;
                    for (var topic : available) {
                        if (topic.path.equals(path)) {
                            selected.add(topic);
                            matched = true;
                        }
                    }
                    if (!matched) throw invalid();
                }
            } else if (id == null && tag(item, WSN, "MessageContent") && ITEM.equals(dialect)) {
                var match = SOURCE.matcher(expression);
                if (!match.matches() || (expression.contains("tt:") && !TYPES.equals(item.lookupNamespaceURI("tt"))))
                    throw invalid();
                id = match.group(3);
            } else throw invalid();
        }
        if (id == null && selected == null) throw invalid();
        return new EventFilter(selected == null ? available : Set.copyOf(selected), id);
    }

    boolean accepts(EventSource.State state) {
        return topics.contains(state.topic()) && (source == null || source.equals(state.source()));
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Unsupported event filter"); }
}
