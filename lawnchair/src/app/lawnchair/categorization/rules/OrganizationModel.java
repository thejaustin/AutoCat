package app.lawnchair.categorization.rules;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Learns where someone keeps their apps from the apps they already placed, and suggests a place for another one.
 * A place is a tab, or a folder in a tab. The tab is chosen first, then a folder in it.
 *
 * Every app becomes a list of weighted traits: maker, words in its name, its {@link AppCategoryRules} category, what it
 * can do and which permissions it asks for. Two learners look at them and their answers are averaged: a classifier trained
 * on all placed apps, and the most similar placed apps. Training takes about a second for a thousand apps and happens on
 * first use. Offline, no Android classes, and the same input always gives the same answer.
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
        /** Anything else the system knows, such as requested permissions. Only compared with other apps' signals. */
        public final Collection<String> signals;

        public App(String packageName, String label, int declared, int abilities) {
            this(packageName, label, declared, abilities, Collections.<String>emptyList());
        }

        public App(String packageName, String label, int declared, int abilities, Collection<String> signals) {
            this.packageName = packageName;
            this.label = label;
            this.declared = declared;
            this.abilities = abilities;
            this.signals = signals;
        }
    }

    public static final class Suggestion {
        public final String tab;
        /** 0..1: how likely the tab is right. */
        public final float tabConfidence;
        /** The best folder in that tab, or null when similar apps are kept loose in the tab. */
        public final String folder;
        /** 0..1: how likely the folder is right, other tabs included. */
        public final float folderConfidence;
        /** Up to three similar apps that are already there. */
        public final List<String> because;

        Suggestion(String tab, float tabConfidence, String folder, float folderConfidence, List<String> because) {
            this.tab = tab;
            this.tabConfidence = tabConfidence;
            this.folder = folder;
            this.folderConfidence = folderConfidence;
            this.because = because;
        }
    }

    /** Weight of one signal; an app has many, a name only a few words. */
    private static final float SIGNAL = 0.8f;
    private static final int NEIGHBOURS = 12;
    private static final int ROUNDS = 150;
    private static final float DECAY = 0.0005f;

    private static final class Row {
        final String label, place;
        final Map<String, Float> traits;
        int[] at;
        float[] weight;

        Row(String label, String place, Map<String, Float> traits) {
            this.label = label;
            this.place = place;
            this.traits = traits;
        }
    }

    private final List<Row> rows = new ArrayList<>();
    /** Place to tab; a tab itself maps to itself. */
    private final Map<String, String> tabs = new LinkedHashMap<>();
    private Map<String, Integer> index;
    private float[] rarity;
    private Classifier byTab, byPlace;

    /** A place that exists, with its visible name, so that a "Weather" folder attracts weather apps even when empty. */
    public void addPlace(String place, String tab, String name) {
        if (tabs.put(place, tab) != null) return;
        rows.add(new Row(null, place, traits(new App("", name == null ? "" : name, -1, 0))));
        index = null;
    }

    /** An app the user keeps in this place. */
    public void learn(App app, String place) {
        if (!tabs.containsKey(place)) return;
        rows.add(new Row(app.label, place, traits(app)));
        index = null;
    }

    public synchronized Suggestion suggest(App app) {
        if (rows.isEmpty()) return null;
        if (index == null) train();
        Row q = new Row(app.label, null, traits(app));
        encode(q);
        if (q.at.length == 0) return null;

        // The most similar placed apps, the closest counting most.
        final float[] like = new float[rows.size()];
        Integer[] order = new Integer[like.length];
        float[] dense = new float[rarity.length];
        for (int i = 0; i < q.at.length; i++) dense[q.at[i]] = q.weight[i];
        for (int r = 0; r < like.length; r++) {
            Row row = rows.get(r);
            float s = 0;
            for (int i = 0; i < row.at.length; i++) s += row.weight[i] * dense[row.at[i]];
            like[r] = s;
            order[r] = r;
        }
        Arrays.sort(order, new java.util.Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) {
                int c = Float.compare(like[b], like[a]);
                return c != 0 ? c : a.compareTo(b);
            }
        });
        Map<String, Float> near = new HashMap<>(), nearTab = new HashMap<>();
        float sum = 0.05f; // so that a few faint likenesses never look certain
        for (int n = 0; n < Math.min(NEIGHBOURS, order.length); n++) sum += like[order[n]] * like[order[n]];
        for (int n = 0; n < Math.min(NEIGHBOURS, order.length); n++) {
            Row row = rows.get(order[n]);
            float share = like[order[n]] * like[order[n]] / sum;
            add(near, row.place, share);
            add(nearTab, tabs.get(row.place), share);
        }

        Map<String, Float> tabScore = average(byTab.ask(q), nearTab), placeScore = average(byPlace.ask(q), near);
        String tab = best(tabScore);
        if (tab == null) return null;
        Map<String, Float> folders = new HashMap<>();
        for (Map.Entry<String, Float> e : placeScore.entrySet()) {
            if (tab.equals(tabs.get(e.getKey())) && !tab.equals(e.getKey())) folders.put(e.getKey(), e.getValue());
        }
        String folder = best(folders);
        // Similar apps are rather kept loose in the tab.
        if (folder != null && placeScore.containsKey(tab) && folders.get(folder) < placeScore.get(tab)) folder = null;
        List<String> because = new ArrayList<>();
        for (int n = 0; n < Math.min(NEIGHBOURS, order.length) && because.size() < 3; n++) {
            Row row = rows.get(order[n]);
            if (row.label == null || like[order[n]] < 0.1f || because.contains(row.label)) continue;
            if (folder != null ? row.place.equals(folder) : tab.equals(tabs.get(row.place))) because.add(row.label);
        }
        return new Suggestion(tab, tabScore.get(tab), folder, folder == null ? 0 : folders.get(folder), because);
    }

    // ── Learning ──

    private void train() {
        Map<String, Integer> seen = new HashMap<>();
        for (Row r : rows) for (String t : r.traits.keySet()) {
            Integer n = seen.get(t);
            seen.put(t, n == null ? 1 : n + 1);
        }
        index = new HashMap<>();
        List<String> names = new ArrayList<>(seen.keySet());
        Collections.sort(names);
        List<Float> rare = new ArrayList<>();
        for (String t : names) {
            int n = seen.get(t);
            if (n < 2) continue; // nothing to compare with
            index.put(t, rare.size());
            rare.add((float) Math.log((rows.size() + 1) / (n + 0.5f)));
        }
        rarity = new float[rare.size()];
        for (int i = 0; i < rarity.length; i++) rarity[i] = Math.max(0, rare.get(i));
        List<String> tabOf = new ArrayList<>(), placeOf = new ArrayList<>();
        for (Row r : rows) {
            encode(r);
            tabOf.add(tabs.get(r.place));
            placeOf.add(r.place);
        }
        byTab = new Classifier(rows, tabOf, rarity.length);
        byPlace = new Classifier(rows, placeOf, rarity.length);
    }

    /** Known traits only, rare ones weigh more, and every app has the same total length. */
    private void encode(Row r) {
        int n = 0;
        int[] at = new int[r.traits.size()];
        float[] weight = new float[at.length];
        float length = 0;
        List<String> names = new ArrayList<>(r.traits.keySet());
        Collections.sort(names);
        for (String t : names) {
            Integer i = index.get(t);
            if (i == null) continue;
            at[n] = i;
            weight[n] = r.traits.get(t) * rarity[i];
            length += weight[n] * weight[n];
            n++;
        }
        length = length == 0 ? 1 : (float) Math.sqrt(length);
        for (int i = 0; i < n; i++) weight[i] /= length;
        r.at = Arrays.copyOf(at, n);
        r.weight = Arrays.copyOf(weight, n);
    }

    /** Multinomial logistic regression, trained with momentum on all rows at once. */
    private static final class Classifier {
        private final String[] names;
        /** [trait][class]; the last trait is always on. */
        private final float[][] w;

        Classifier(List<Row> rows, List<String> classes, int traits) {
            List<String> all = new ArrayList<>(new HashSet<>(classes));
            Collections.sort(all);
            names = all.toArray(new String[0]);
            Map<String, Integer> number = new HashMap<>();
            for (int i = 0; i < names.length; i++) number.put(names[i], i);
            int[] truth = new int[rows.size()];
            for (int i = 0; i < truth.length; i++) truth[i] = number.get(classes.get(i));

            w = new float[traits + 1][names.length];
            float[][] step = new float[traits + 1][names.length], slope = new float[traits + 1][names.length];
            float[] p = new float[names.length];
            for (int round = 0; round < ROUNDS; round++) {
                for (float[] s : slope) Arrays.fill(s, 0);
                for (int r = 0; r < truth.length; r++) {
                    Row row = rows.get(r);
                    answer(row, p);
                    p[truth[r]] -= 1;
                    for (int i = 0; i < row.at.length; i++) {
                        float[] s = slope[row.at[i]];
                        for (int k = 0; k < p.length; k++) s[k] += p[k] * row.weight[i];
                    }
                    for (int k = 0; k < p.length; k++) slope[traits][k] += p[k] * 0.3f;
                }
                for (int t = 0; t <= traits; t++) for (int k = 0; k < p.length; k++) {
                    step[t][k] = 0.9f * step[t][k] - (slope[t][k] / truth.length + DECAY * w[t][k]);
                    w[t][k] += step[t][k];
                }
            }
        }

        private void answer(Row row, float[] p) {
            for (int k = 0; k < p.length; k++) p[k] = w[w.length - 1][k] * 0.3f;
            for (int i = 0; i < row.at.length; i++) {
                float[] t = w[row.at[i]];
                for (int k = 0; k < p.length; k++) p[k] += t[k] * row.weight[i];
            }
            float max = p[0], sum = 0;
            for (float v : p) max = Math.max(max, v);
            for (int k = 0; k < p.length; k++) sum += p[k] = (float) Math.exp(p[k] - max);
            for (int k = 0; k < p.length; k++) p[k] /= sum;
        }

        Map<String, Float> ask(Row row) {
            float[] p = new float[names.length];
            answer(row, p);
            Map<String, Float> out = new HashMap<>();
            for (int k = 0; k < p.length; k++) out.put(names[k], p[k]);
            return out;
        }
    }

    private static Map<String, Float> average(Map<String, Float> a, Map<String, Float> b) {
        Map<String, Float> out = new HashMap<>();
        for (Map.Entry<String, Float> e : a.entrySet()) add(out, e.getKey(), e.getValue() / 2);
        for (Map.Entry<String, Float> e : b.entrySet()) add(out, e.getKey(), e.getValue() / 2);
        return out;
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
        for (String s : app.signals) out.put("s:" + s, SIGNAL);
        return out;
    }

    private static String stem(String w) { return w.length() > 3 && w.endsWith("s") ? w.substring(0, w.length() - 1) : w; }

    private static void add(Map<String, Float> m, String k, float v) {
        Float old = m.get(k);
        m.put(k, old == null ? v : old + v);
    }
}
