package dev.lyn.runtime;

/** Trusted pre-rendered HTML node returned by every .lynk component. */
public final class LynNode {
    private final String html;
    /** Whether the HTML is one element, which can then be the root of an island. */
    private final boolean element;

    public LynNode(String html) { this(html, false); }

    public LynNode(String html, boolean element) {
        this.html = html == null ? "" : html;
        this.element = element;
    }

    public boolean isElement() { return element; }

    public String html() { return html; }

    @Override
    public String toString() { return html; }
}
