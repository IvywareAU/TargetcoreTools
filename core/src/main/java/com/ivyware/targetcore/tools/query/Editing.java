package com.ivyware.targetcore.tools.query;

import com.ivyware.targetcore.tools.index.CppFileScanner;
import com.ivyware.targetcore.tools.index.Index;
import com.ivyware.targetcore.tools.index.Indexer;
import com.ivyware.targetcore.tools.index.Model.ClassDecl;
import com.ivyware.targetcore.tools.index.Model.FunctionDef;
import com.ivyware.targetcore.tools.index.Model.IdUse;
import com.ivyware.targetcore.tools.index.Model.MapDef;
import com.ivyware.targetcore.tools.index.Model.MapEntry;
import com.ivyware.targetcore.tools.index.Model.MessageIdDef;
import com.ivyware.targetcore.tools.index.Model.SourceLoc;
import com.ivyware.targetcore.tools.index.Model.UseKind;
import com.ivyware.targetcore.tools.live.LiveStats;
import com.ivyware.targetcore.tools.live.LiveStats.TopicStats;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * L2 editing and L3 live answers over one {@link MessageInfo}: completion, rename, code lenses,
 * inlay hints and the live hover section (docs/lsp-l2-l3.md). Pure functions of the index and,
 * where given, the live figures.
 */
public final class Editing {
    /** Folders the indexer skips but a rename must still reach: they hold sources that compile. */
    static final Set<String> RENAME_EXTRA_FOLDERS = Set.of("test", "tests", "examples");

    private static final Pattern ENTRY_OPEN = Pattern.compile("\\bON_(?:P2Pee|Snc)\\w*\\(\\s*([A-Za-z_]\\w*)?$");
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_]\\w*");

    private final MessageInfo info;
    private final Index index;

    public Editing(MessageInfo info) {
        this.info = info;
        this.index = info.index();
    }

    // ---- completion ------------------------------------------------------------------------

    /** A completion: the ID, its wire literal and handler count, and the text it replaces. */
    public record Completion(String id, String detail, String documentation, int replaceFromColumn) {}

    /**
     * Message IDs to complete at 1-based UTF-16 {@code column} of {@code lineText}. Empty unless
     * the word before the cursor starts with {@code P2Pmsg}, or the cursor is in the first
     * argument of a map entry macro, so the C++ server keeps every other completion.
     */
    public List<Completion> completions(String lineText, int column) {
        int cur = Math.min(Math.max(column - 1, 0), lineText.length());
        String before = lineText.substring(0, cur);
        int start = cur;
        while (start > 0 && (Character.isLetterOrDigit(before.charAt(start - 1)) || before.charAt(start - 1) == '_')) start--;
        String word = before.substring(start);
        boolean inEntry = ENTRY_OPEN.matcher(before).find();
        if (!inEntry && !word.startsWith("P2Pmsg")) return List.of();
        String w = word.toLowerCase(Locale.ROOT);
        List<Completion> out = new ArrayList<>();
        for (String id : index.definedIds()) {
            if (!id.toLowerCase(Locale.ROOT).startsWith(w) && !(inEntry && id.toLowerCase(Locale.ROOT).contains(w))) continue;
            String lit = info.wireLiteral(id);
            int handlers = handlerCount(id);
            MessageIdDef d = index.definitionsOf(id).getFirst();
            out.add(new Completion(id,
                    (lit == null ? d.rawValue() : "\"" + lit + "\"") + " · " + handlers + (handlers == 1 ? " handler" : " handlers"),
                    d.docComment(), start + 1));
        }
        return out;
    }

    // ---- rename ----------------------------------------------------------------------------

    /** Replace {@code length} chars at {@code loc} with {@code newText}. */
    public record Edit(SourceLoc loc, int length, String newText) {}

    /** Edits per file, plus notes for the user (e.g. wire twins that keep their names). */
    public record RenameResult(Map<Path, List<Edit>> edits, List<String> notes) {
        public int count() {
            return edits.values().stream().mapToInt(List::size).sum();
        }
    }

    /**
     * Renames a message ID: its definitions and every use in the index, plus whole-word matches in
     * the test/ and examples/ folders under the index roots (the indexer skips them, the build
     * doesn't). Wire twins keep their names.
     *
     * @throws IllegalArgumentException if the ID is unknown or the new name is not usable
     */
    public RenameResult rename(String id, String newName) {
        if (MessageInfo.isCpp23Symbol(id)) {
            throw new IllegalArgumentException("renaming C++23 message types (" + id + ") is not supported");
        }
        if (!info.isKnown(id)) throw new IllegalArgumentException(id + " is not a known message ID");
        if (!IDENT.matcher(newName).matches()) throw new IllegalArgumentException("'" + newName + "' is not a C++ identifier");
        if (!newName.startsWith(CppFileScanner.ID_PREFIX)) {
            throw new IllegalArgumentException("a message ID must start with " + CppFileScanner.ID_PREFIX
                    + " (the index only follows names with that prefix)");
        }
        if (newName.equals(id)) throw new IllegalArgumentException("the new name is the current name");
        if (info.isKnown(newName) || !index.usesOf(newName).isEmpty()) {
            throw new IllegalArgumentException(newName + " is already a message ID");
        }
        Map<Path, List<Edit>> edits = new TreeMap<>();
        for (MessageIdDef d : index.definitionsOf(id)) add(edits, new Edit(d.loc(), id.length(), newName));
        for (IdUse u : index.usesOf(id)) add(edits, new Edit(u.loc(), id.length(), newName));
        List<String> notes = new ArrayList<>();
        int extra = outsideIndex(id, newName, edits);
        if (extra > 0) notes.add(extra + " more in test/ or examples/ folders, which the index skips");
        List<String> twins = info.wireTwins(id);
        if (!twins.isEmpty()) {
            notes.add("same wire literal, not renamed: " + String.join(", ", twins));
        }
        return new RenameResult(edits, notes);
    }

    private static void add(Map<Path, List<Edit>> edits, Edit e) {
        List<Edit> l = edits.computeIfAbsent(e.loc().file(), k -> new ArrayList<>());
        if (l.stream().noneMatch(x -> x.loc().equals(e.loc()))) l.add(e);
    }

    private int outsideIndex(String id, String newName, Map<Path, List<Edit>> edits) {
        Set<Path> indexed = new HashSet<>();
        index.files().forEach(f -> indexed.add(f.file()));
        Indexer all = new Indexer(true);
        int n = 0;
        CppFileScanner scanner = null;
        try {
            for (Path root : index.roots()) {
                Path r = root.toAbsolutePath().normalize();
                for (Path f : all.sourceFiles(r)) {
                    if (indexed.contains(f) || !underExtraFolder(r, f)) continue;
                    String text;
                    try {
                        text = Indexer.read(f);
                    } catch (IOException e) {
                        continue;
                    }
                    if (!text.contains(id)) continue;
                    if (scanner == null) scanner = new CppFileScanner();
                    // Scanned like an indexed file, so comments and strings are left alone.
                    var scan = scanner.scan(f, text);
                    for (MessageIdDef d : scan.idDefs()) {
                        if (d.macroName().equals(id)) {
                            add(edits, new Edit(d.loc(), id.length(), newName));
                            n++;
                        }
                    }
                    for (IdUse u : scan.uses()) {
                        if (u.name().equals(id)) {
                            add(edits, new Edit(u.loc(), id.length(), newName));
                            n++;
                        }
                    }
                }
            }
        } finally {
            if (scanner != null) scanner.close();
        }
        return n;
    }

    private static boolean underExtraFolder(Path root, Path f) {
        Path rel = root.relativize(f);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            if (RENAME_EXTRA_FOLDERS.contains(rel.getName(i).toString().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    // ---- code lens -------------------------------------------------------------------------

    /** A lens above a handler: one per message it handles. */
    public record Lens(SourceLoc loc, String id, String title) {}

    /** Lenses for every handler function defined in {@code file}. */
    public List<Lens> lenses(Path file, LiveStats live) {
        Map<FunctionDef, Map<String, Boolean>> handled = new LinkedHashMap<>();
        for (MapDef map : index.maps()) {
            List<String> classes = new ArrayList<>();
            classes.add(map.className());
            classes.addAll(index.baseChain(map).classNames());
            for (MapEntry e : map.entries()) {
                if (e.messageArg() == null || e.handler() == null) continue;
                for (String cls : classes) {
                    List<FunctionDef> fds = index.functionsNamed(cls + "::" + e.handler());
                    if (fds.isEmpty() && index.methodsNamed(cls + "::" + e.handler()).isEmpty()) continue;
                    for (FunctionDef fd : fds) {
                        if (fd.loc().file().equals(file)) {
                            handled.computeIfAbsent(fd, k -> new LinkedHashMap<>()).merge(e.messageArg(), e.isCatch(), Boolean::logicalAnd);
                        }
                    }
                    break; // the first class declaring the name hides the rest
                }
            }
        }
        List<Lens> out = new ArrayList<>();
        handled.forEach((fd, ids) -> ids.forEach((id, isCatch) -> {
            int senders = senderCount(id);
            int handlers = handlerCount(id);
            StringBuilder t = new StringBuilder(id);
            if (isCatch) t.append(" (catch)");
            t.append(": ").append(senders).append(senders == 1 ? " sender, " : " senders, ")
                    .append(handlers).append(handlers == 1 ? " handler" : " handlers");
            liveSummary(id, live).ifPresent(s -> t.append(" · ").append(s));
            out.add(new Lens(fd.loc(), id, t.toString()));
        }));
        return out;
    }

    /**
     * C++23 (PLAN-CPP23.md N3): a lens above each hub class defined in {@code file}, with how many
     * live hubs of that class the attached node's {@code tree} lists. Empty until a tree is seen.
     */
    public List<Lens> hubLenses(Path file, LiveStats live) {
        if (live == null || !live.hasTree()) return List.of();
        List<Lens> out = new ArrayList<>();
        for (ClassDecl c : index.classes()) {
            if (!c.loc().file().equals(file) || !isHubClass(c)) continue;
            int n = live.instances(c.name()).orElse(0);
            out.add(new Lens(c.loc(), c.name(), n + (n == 1 ? " live hub" : " live hubs")
                    + " of " + live.treeHubs() + " in the tree"));
        }
        return out;
    }

    /** True when the class derives, through classes in the index, from {@code targetcore::hub}. */
    public boolean isHubClass(ClassDecl c) {
        Set<String> seen = new HashSet<>();
        List<ClassDecl> todo = new ArrayList<>(List.of(c));
        while (!todo.isEmpty()) {
            ClassDecl k = todo.removeLast();
            if (!seen.add(k.name())) continue;
            for (String base : k.bases()) {
                String b = base.strip();
                if (b.equals("targetcore::hub") || b.equals("hub") && !k.name().equals("hub")) return true;
                String last = b.contains("::") ? b.substring(b.lastIndexOf("::") + 2) : b;
                index.classNamed(last).ifPresent(todo::add);
            }
        }
        return false;
    }

    /** Send sites of the ID and its wire twins. */
    public int senderCount(String id) {
        int n = 0;
        for (String name : group(id)) {
            for (IdUse u : index.usesOf(name)) if (u.kind() == UseKind.SEND) n++;
        }
        return n;
    }

    /** Map entries for the ID and its wire twins. */
    public int handlerCount(String id) {
        int n = 0;
        for (String name : group(id)) n += index.entriesFor(name).size();
        return n;
    }

    private Set<String> group(String id) {
        Set<String> out = new LinkedHashSet<>();
        out.add(id);
        out.addAll(info.wireTwins(id));
        return out;
    }

    // ---- live (L3) -------------------------------------------------------------------------

    /** "12 seen, 0.4/s" for a lens, when the node has dispatched the message. */
    public Optional<String> liveSummary(String id, LiveStats live) {
        return topicStats(id, live).map(s -> s.count() + " seen, " + rate(s.ratePerSecond()));
    }

    private Optional<TopicStats> topicStats(String id, LiveStats live) {
        if (live == null) return Optional.empty();
        String lit = info.wireLiteral(id);
        return live.of(lit);
    }

    /** The hover's Live section, or "" when not attached. */
    public String liveHover(String id, LiveStats live, String nodeLabel) {
        if (live == null) return "";
        StringBuilder b = new StringBuilder("\n**Live** (").append(nodeLabel).append(")\n\n");
        Optional<TopicStats> s = topicStats(id, live);
        if (s.isEmpty()) {
            return b.append("Not seen since attaching.\n").toString();
        }
        TopicStats t = s.get();
        b.append("Seen ").append(t.count()).append(", last ").append(LiveStats.ago(live.now() - t.lastSeenMillis()))
                .append(", ").append(rate(t.ratePerSecond())).append(" over the last ")
                .append(LiveStats.RATE_WINDOW.toSeconds()).append(" s\n\n");
        for (String hub : t.hubs()) {
            b.append("- dispatched at `").append(hub).append("`")
                    .append(live.queueDepth(hub).map(q -> ", queue depth " + q).orElse(""))
                    .append(t.hubs().size() > 1 && t.perHub().containsKey(hub)
                            ? ", " + t.perHub().get(hub) + (t.perHub().get(hub) == 1 ? " time" : " times") : "")
                    .append("\n");
        }
        if (live.dropped() > 0) b.append("\n_").append(live.dropped()).append(" traffic records dropped by the node; counts are low._\n");
        return b.toString();
    }

    /** An inlay hint after a send site's ID: the hubs the node dispatched that message at. */
    public record Hint(SourceLoc loc, String label) {}

    public List<Hint> sendHints(Path file, LiveStats live) {
        if (live == null) return List.of();
        List<Hint> out = new ArrayList<>();
        for (IdUse u : index.usesIn(file)) {
            if (u.kind() != UseKind.SEND || !info.isKnown(u.name())) continue;
            topicStats(u.name(), live).filter(s -> !s.hubs().isEmpty()).ifPresent(s -> out.add(new Hint(
                    new SourceLoc(file, u.loc().line(), u.loc().column() + u.name().length()),
                    hubsLabel(s.hubs()))));
        }
        // C++23 sends: set_root(msg::X), send(dst, "topic", ...).
        for (Index.TypeSite t : index.typeSitesIn(file)) {
            if (t.use().kind() != UseKind.SEND || t.wire() == null) continue;
            live.of(t.wire()).filter(s -> !s.hubs().isEmpty()).ifPresent(s -> out.add(new Hint(
                    new SourceLoc(file, t.use().loc().line(), t.use().loc().column() + t.use().text().length()),
                    hubsLabel(s.hubs()))));
        }
        return out;
    }

    /** The hint's label: up to {@link #HINT_HUBS} hubs, then how many more. */
    static String hubsLabel(List<String> hubs) {
        if (hubs.size() <= HINT_HUBS) return "→ " + String.join(", ", hubs);
        return "→ " + String.join(", ", hubs.subList(0, HINT_HUBS)) + " +" + (hubs.size() - HINT_HUBS) + " more";
    }

    static final int HINT_HUBS = 3;

    private static String rate(double perSecond) {
        return perSecond >= 10 ? String.format(Locale.ROOT, "%.0f/s", perSecond)
                : String.format(Locale.ROOT, "%.1f/s", perSecond);
    }
}
