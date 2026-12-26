package app.lawnchair.categorization.rules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Learns where someone keeps their apps from the apps they already placed, and suggests a place for another one.
 * A place is a tab, or a folder in a tab. The tab is chosen first, then a folder in it. Each trait of the new app (maker, words in its
 * name, its {@link AppCategoryRules} category, what it can do) votes for the places where apps with that trait are;
 * a trait that is spread over many places hardly counts. Offline, no Android classes.
 *
 * AutoCat (the launcher) and the Smart Launcher patches carry the same copy of this file (only the package line differs).
 * Change both together.
 */
public final class OrganizationModel {

    public static final class App {
        public final String packageName;
        public final String label;
        public final int declared;
        public final int abilities;

        public App(String packageName, String label, int declared, int abilities) {
            this.packageName = packageName;
            this.label = label;
            this.declared = declared;
            this.abilities = abilities;
        }
    }

    public static final class Suggestion {
        public final String tab;
        /** 0..1: how clearly this tab beats the others. */
        public final float tabConfidence;
        /** The best folder in that tab, or null when none stands out at all. */
        public final String folder;
        /** 0..1: how clearly the folder beats everything else, other tabs included. */
        public final float folderConfidence;
        /** Up to three apps already there that led to it. */
        public final List<String> because;

        Suggestion(String tab, float tabConfidence, String folder, float folderConfidence, List<String> because) {
            this.tab = tab;
            this.tabConfidence = tabConfidence;
            this.folder = folder;
            this.folderConfidence = folderConfidence;
            this.because = because;
        }
    }

    private static final class Trait {
        final Map<String, Integer> places = new HashMap<>();
        final Map<String, List<String>> examples = new HashMap<>();
        int total;
    }

    /** How many sightings make a trait trustworthy. */
    private static final float DOUBT = 1f;
    /** Added to the total, so a single weak vote never looks certain. */
    private static final float DOUBT_SUM = 0.35f;

    private final Map<String, Trait> traits = new HashMap<>();
    private final Map<String, Set<String>> nameWords = new HashMap<>();
    /** Place to tab; a tab itself maps to itself. */
    private final Map<String, String> tabs = new HashMap<>();

    /** A place that exists, with its visible name, so that a "Weather" folder attracts weather apps even when empty. */
    public void addPlace(String place, String tab, String name) {
        tabs.put(place, tab);
        Set<String> words = AppCategoryRules.words(name == null ? "" : name);
        for (String w : new ArrayList<>(words)) words.add(stem(w));
        nameWords.put(place, words);
    }

    /** An app the user keeps in this place. */
    public void learn(App app, String place) {
        for (String t : traits(app).keySet()) {
            Trait trait = traits.get(t);
            if (trait == null) traits.put(t, trait = new Trait());
            Integer n = trait.places.get(place);
            trait.places.put(place, n == null ? 1 : n + 1);
            trait.total++;
            List<String> e = trait.examples.get(place);
            if (e == null) trait.examples.put(place, e = new ArrayList<>());
            if (e.size() < 3) e.add(app.label);
        }
    }

    public Suggestion suggest(App app) {
        Map<String, Float> score = new HashMap<>();
        Map<String, Float> strongest = new HashMap<>();
        Map<String, List<String>> why = new HashMap<>();
        Map<String, Float> mine = traits(app);
        for (Map.Entry<String, Float> t : mine.entrySet()) {
            Trait trait = traits.get(t.getKey());
            if (trait == null) continue;
            for (Map.Entry<String, Integer> p : trait.places.entrySet()) {
                float share = p.getValue() / (trait.total + DOUBT);
                float vote = t.getValue() * share * share * (1f + (float) Math.log(p.getValue()) / 4f);
                add(score, p.getKey(), vote);
                Float s = strongest.get(p.getKey());
                if (s == null || vote > s) {
                    strongest.put(p.getKey(), vote);
                    why.put(p.getKey(), trait.examples.get(p.getKey()));
                }
            }
        }
        Set<String> words = new HashSet<>();
        for (String w : AppCategoryRules.words(app.label)) words.add(stem(w));
        AppCategoryRules.Result r = AppCategoryRules.classify(app.packageName, app.label, app.declared, app.abilities);
        for (Map.Entry<String, Set<String>> place : nameWords.entrySet()) {
            for (String w : words) if (w.length() > 2 && place.getValue().contains(w)) add(score, place.getKey(), 1f);
            if (r != null && r.confidence >= 0.6f && place.getValue().contains(stem(r.category))) add(score, place.getKey(), 0.5f);
        }
        float sum = DOUBT_SUM;
        Map<String, Float> perTab = new HashMap<>(), folders = new HashMap<>();
        for (Map.Entry<String, Float> e : score.entrySet()) {
            String tab = tabs.get(e.getKey());
            if (tab == null) continue;
            sum += e.getValue();
            add(perTab, tab, e.getValue());
        }
        String tab = best(perTab);
        if (tab == null) return null;
        for (Map.Entry<String, Float> e : score.entrySet()) {
            if (tab.equals(tabs.get(e.getKey())) && !tab.equals(e.getKey())) folders.put(e.getKey(), e.getValue());
        }
        // Similar apps loose in the tab: fewer than in the folder, they don't count against it. More, and loose it is.
        float loose = score.containsKey(tab) ? score.get(tab) : 0;
        String folder = best(folders);
        if (folder != null && folders.get(folder) < loose) folder = null;
        List<String> because = why.get(folder != null ? folder : tab);
        return new Suggestion(tab, perTab.get(tab) / sum, folder, folder == null ? 0 : folders.get(folder) / (sum - loose),
                because == null ? new ArrayList<String>() : because);
    }

    private static String best(Map<String, Float> m) {
        String best = null;
        for (Map.Entry<String, Float> e : m.entrySet()) {
            // Equal scores are settled by name, so the same app always gets the same answer.
            int c = best == null ? 1 : e.getValue().compareTo(m.get(best));
            if (c > 0 || (c == 0 && e.getKey().compareTo(best) < 0)) best = e.getKey();
        }
        return best;
    }

    /** Trait to weight. */
    private static Map<String, Float> traits(App app) {
        Map<String, Float> out = new HashMap<>();
        String pkg = app.packageName.toLowerCase(java.util.Locale.ROOT);
        String[] parts = pkg.split("\\.");
        // The maker. Too broad for the giants, whose share is spread out and therefore counts little by itself.
        if (parts.length > 1) out.put("m:" + parts[0] + "." + parts[1], 1f);
        if (parts.length > 3) out.put("m:" + parts[0] + "." + parts[1] + "." + parts[2], 1f);
        for (String w : AppCategoryRules.words(app.label)) if (w.length() > 2) out.put("w:" + stem(w), 1.5f);
        for (String w : AppCategoryRules.packageWords(app.packageName)) {
            if (w.length() > 2 && !out.containsKey("w:" + stem(w))) out.put("w:" + stem(w), 0.8f);
        }
        AppCategoryRules.Result r = AppCategoryRules.classify(app.packageName, app.label, app.declared, app.abilities);
        if (r != null) out.put("c:" + r.category, r.confidence >= 0.6f ? 2f : 0.5f);
        for (String topic : AppCategoryRules.topics(app.packageName, app.label)) out.put("t:" + topic, 2f);
        for (int bit = 1; bit <= AppCategoryRules.IS_FILES; bit <<= 1) {
            if ((app.abilities & bit) != 0) out.put("a:" + bit, Integer.bitCount(app.abilities) > 3 ? 0.3f : 1f);
        }
        return out;
    }

    private static String stem(String w) { return w.length() > 3 && w.endsWith("s") ? w.substring(0, w.length() - 1) : w; }

    private static void add(Map<String, Float> m, String k, float v) {
        Float old = m.get(k);
        m.put(k, old == null ? v : old + v);
    }
}
