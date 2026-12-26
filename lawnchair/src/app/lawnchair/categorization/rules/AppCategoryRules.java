package app.lawnchair.categorization.rules;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Decides what kind of app something is from what the phone already knows: its name, its package, the category it
 * declares and what it can do. Offline, no Android classes, and it answers null rather than guess.
 *
 * AutoCat (the launcher) and the Smart Launcher patches carry the same copy of this file (only the package line differs).
 * Change both together.
 */
public final class AppCategoryRules {

    public static final String PHONE = "phone", INTERNET = "internet", GAMES = "games", MEDIA = "media",
            UTILITY = "utility", SETTINGS = "settings", SOCIAL = "social", CAMERA = "camera", NAVIGATION = "navigation",
            READING = "reading", MUSIC = "music", ENTERTAIN = "entertain", PRODUCTIVITY = "productivity",
            SHOPPING = "shopping", FINANCE = "finance", BUSINESS = "business", EDUCATION = "education", TRAVEL = "travel",
            LIFESTYLE = "lifestyle", FITNESS = "fitness", WEATHER = "weather", CUSTOMIZE = "theming";

    /** What an app can do, as far as Android's intent filters tell. Combined as bits. */
    public static final int CAN_BROWSE = 1, IS_LAUNCHER = 1 << 1, CAN_DIAL = 1 << 2, CAN_SMS = 1 << 3, CAN_MAIL = 1 << 4,
            CAN_CAPTURE = 1 << 5, CAN_MAP = 1 << 6, IS_MUSIC = 1 << 7, IS_GALLERY = 1 << 8, IS_CALENDAR = 1 << 9,
            IS_CALCULATOR = 1 << 10, IS_WEATHER = 1 << 11, IS_CONTACTS = 1 << 12, IS_FILES = 1 << 13;

    public static final class Result {
        public final String category;
        /** 0..1. From 0.9 the app is known or says so itself; below 0.6 it is only a hint. */
        public final float confidence;
        public final String reason;

        Result(String category, float confidence, String reason) {
            this.category = category;
            this.confidence = confidence;
            this.reason = reason;
        }
    }

    private AppCategoryRules() {}

    /** @param declared ApplicationInfo.category, or -1. */
    public static Result classify(String packageName, String label, int declared, int abilities) {
        String pkg = packageName == null ? "" : packageName.toLowerCase(Locale.ROOT);
        String known = known(pkg);
        if (known != null) return new Result(known, 0.95f, "Known app");

        String declaredCategory = declared(declared);
        // Google Play fills in "productivity" and "social" for all sorts of apps, so those two only support other evidence.
        boolean firm = declaredCategory != null && !PRODUCTIVITY.equals(declaredCategory) && !SOCIAL.equals(declaredCategory);
        if (firm && !NAVIGATION.equals(declaredCategory)) return new Result(declaredCategory, 0.9f, "Declared by the app");

        Map<String, Float> score = new HashMap<>();
        if (declaredCategory != null) add(score, declaredCategory, firm ? 3f : 1f);
        addAbilities(score, abilities);
        addWords(score, words(label == null || label.equals(packageName) ? "" : label), 3f);
        addWords(score, packageWords(packageName == null ? "" : packageName), 2f);

        String best = null;
        float top = 0, second = 0;
        for (Map.Entry<String, Float> e : score.entrySet()) {
            float v = e.getValue();
            // Equal scores are settled by name, so the same app always gets the same answer.
            if (v > top || (v == top && best != null && e.getKey().compareTo(best) < 0)) {
                second = top;
                top = v;
                best = e.getKey();
            } else if (v > second) {
                second = v;
            }
        }
        if (best == null) return null;
        if (top < 2f) return declaredCategory == null ? null : new Result(declaredCategory, 0.5f, "Declared by the app");
        return new Result(best, top - second >= 2f ? 0.8f : 0.6f, "Name and abilities");
    }

    private static String declared(int category) {
        switch (category) {
            case 0: return GAMES;
            case 1: return MUSIC;
            case 2: return MEDIA;
            case 3: return CAMERA;
            case 4: return SOCIAL;
            case 5: return READING;
            case 6: return NAVIGATION;
            case 7: return PRODUCTIVITY;
            default: return null;
        }
    }

    private static void addAbilities(Map<String, Float> score, int a) {
        // Opening links, mail or maps is a side job for most apps, so those only add to other evidence.
        // An automation or app manager answers to almost everything, which says nothing about what it is for.
        if (Integer.bitCount(a) > 3) return;
        if ((a & IS_LAUNCHER) != 0) add(score, CUSTOMIZE, 4f);
        if ((a & IS_WEATHER) != 0) add(score, WEATHER, 5f);
        if ((a & IS_MUSIC) != 0) add(score, MUSIC, 4f);
        if ((a & IS_GALLERY) != 0) add(score, CAMERA, 3f);
        if ((a & CAN_CAPTURE) != 0) add(score, CAMERA, 4f);
        if ((a & IS_CALENDAR) != 0) add(score, PRODUCTIVITY, 4f);
        if ((a & IS_CALCULATOR) != 0) add(score, UTILITY, 4f);
        if ((a & IS_FILES) != 0) add(score, UTILITY, 4f);
        if ((a & IS_CONTACTS) != 0) add(score, PHONE, 4f);
        if ((a & CAN_DIAL) != 0) add(score, PHONE, 1f);
        if ((a & CAN_SMS) != 0) add(score, PHONE, 1f);
        if ((a & CAN_MAIL) != 0) add(score, PHONE, 1f);
        if ((a & CAN_BROWSE) != 0) add(score, INTERNET, 1f);
        if ((a & CAN_MAP) != 0 && (a & IS_WEATHER) == 0) add(score, NAVIGATION, 1f);
    }

    private static void addWords(Map<String, Float> score, Set<String> words, float weight) {
        Set<String> seen = new HashSet<>();
        for (String w : words) {
            String c = WORDS.get(w);
            if (c == null && w.endsWith("s")) c = WORDS.get(w.substring(0, w.length() - 1));
            if (c == null) c = compound(w);
            if (c == null) continue;
            // "Weather" next to "map" or "widget" is still weather: the topic outranks the form it comes in.
            float v = weight * (FORMS.contains(w) || FORMS.contains(singular(w)) ? 0.5f : 1f);
            add(score, c, seen.add(c) ? v : v * 0.5f);
        }
    }

    /** Joined words such as "batteryguru" or "iconpack". Only long, unmistakable words count inside another one. */
    private static String compound(String w) {
        if (w.length() < 7) return null;
        for (String part : PARTS) if (w.contains(part)) return WORDS.get(part);
        return null;
    }

    /** The subject words an app is about ("weather", "wallpaper"), also when joined into a longer one. */
    static Set<String> topics(String packageName, String label) {
        Set<String> out = new HashSet<>();
        Set<String> all = words(label == null ? "" : label);
        all.addAll(packageWords(packageName));
        for (String w : all) for (String part : PARTS) if (w.contains(part)) out.add(part);
        return out;
    }

    private static String singular(String w) { return w.endsWith("s") ? w.substring(0, w.length() - 1) : w; }

    private static void add(Map<String, Float> m, String key, float v) {
        Float old = m.get(key);
        m.put(key, old == null ? v : old + v);
    }

    static Set<String> packageWords(String pkg) {
        Set<String> all = words(pkg);
        all.removeAll(NOISE);
        return all;
    }

    /** Splits on anything that isn't a letter or digit, and at camelCase borders. Also yields neighbours joined. */
    static Set<String> words(String text) {
        Set<String> out = new java.util.LinkedHashSet<>();
        String prev = null;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : ' ';
            boolean letter = Character.isLetterOrDigit(c);
            boolean border = letter && cur.length() > 0 && Character.isUpperCase(c)
                    && Character.isLowerCase(text.charAt(i - 1));
            if ((!letter || border) && cur.length() > 0) {
                String w = cur.toString().toLowerCase(Locale.ROOT);
                out.add(w);
                if (prev != null) out.add(prev + w);
                prev = w;
                cur.setLength(0);
            }
            if (letter) cur.append(c);
        }
        return out;
    }

    /** The longest listed prefix that ends at a dot (or is the whole name). */
    private static String known(String pkg) {
        String p = pkg;
        while (!p.isEmpty()) {
            String c = KNOWN.get(p);
            if (c != null) return c;
            int dot = p.lastIndexOf('.');
            if (dot < 0) return null;
            p = p.substring(0, dot);
        }
        return null;
    }

    private static final Map<String, String> KNOWN = new HashMap<>();
    private static final Map<String, String> WORDS = new HashMap<>();
    private static final Set<String> NOISE = set("com org net io dev app apps android google samsung sec mobile the github gh me co de"
            + " free pro lite debug beta nightly release client main activity play");
    /** Words for the shape of an app rather than its subject; they count half. */
    private static final Set<String> FORMS = set("widget manager map tracker assistant tool toolkit search store video"
            + " photo recorder player monitor");
    private static final String[] PARTS = ("weather iconpack wallpaper launcher keyboard calendar calculator battery browser"
            + " flashlight podcast fitness workout recipe shizuku filemanager fileexplorer explorer callrecorder permission"
            + " accessibility navigation language messenger notification authenticator translator").split(" ");

    private static Set<String> set(String s) { return new HashSet<>(java.util.Arrays.asList(s.trim().split("\\s+"))); }
    private static void known(String c, String s) { for (String p : s.trim().split("\\s+")) KNOWN.put(p, c); }
    private static void words(String c, String s) { for (String w : s.trim().split("\\s+")) WORDS.put(w, c); }

    static {
        known(PHONE, "com.whatsapp org.thoughtcrime.securesms org.telegram com.viber com.skype com.discord com.slack us.zoom"
                + " com.microsoft.teams com.google.android.apps.messaging com.google.android.dialer com.google.android.contacts"
                + " com.google.android.gm com.google.android.apps.googlevoice com.google.android.apps.tachyon com.facebook.orca"
                + " com.beeper com.tencent.mm jp.naver.line com.kakao.talk com.microsoft.office.outlook com.yahoo.mobile.client.android.mail"
                + " ch.protonmail net.thunderbird com.fsck.k9 me.proton.android.mail com.readdle.spark com.samsung.android.dialer"
                + " com.samsung.android.app.contacts com.samsung.android.messaging com.samsung.vvm com.truecaller im.vector.app"
                + " com.groupme com.google.android.apps.dynamite com.google.android.apps.meetings com.wire network.loki.messenger");
        known(SOCIAL, "com.facebook.katana com.facebook.lite com.instagram com.twitter com.reddit com.snapchat com.zhiliaoapp.musically"
                + " com.linkedin com.pinterest com.tumblr org.joinmastodon xyz.blueskyweb com.laurencedawson.reddit_sync"
                + " com.bereal com.quora com.nextdoor com.tinder com.bumble co.hinge com.okcupid com.meetup com.strava.social"
                + " tv.twitch.android.social com.vkontakte com.clubhouse");
        known(CAMERA, "com.instagram.basel com.google.android.apps.photos com.google.android.apps.photosgo com.google.android.googlecamera"
                + " com.sec.android.app.camera com.sec.android.gallery3d com.samsung.android.app.galaxyraw com.samsung.android.app.cameraassistant"
                + " com.samsung.android.gallery com.niksoftware.snapseed com.adobe.lrmobile com.adobe.psmobile com.vsco.cam com.picsart"
                + " app.alextran.immich com.canva com.snap.lensstudio tv.plex.photos deckers.thibault.aves com.lemon.lvoverseas"
                + " com.samsung.android.imageenhancer com.camerasideas.instashot");
        known(MUSIC, "com.spotify com.google.android.apps.youtube.music app.morphe.android.apps.youtube.music com.amazon.mp3"
                + " com.soundcloud com.pandora deezer com.aspiro.tidal com.apple.android.music com.shazam com.bandcamp com.clearchannel"
                + " com.genius com.audible.music fm.last tunein com.bandlab com.google.android.apps.pixel.nowplaying com.touchtunes"
                + " com.shub39.rush org.listenbrainz com.maxmpz com.sirius com.sonos com.google.android.apps.podcasts au.com.shiftyjelly"
                + " com.bose tv.plex.labs.plexamp com.hark com.steinberg com.yousician com.songkick com.sec.android.app.music");
        known(ENTERTAIN, "com.netflix com.hulu com.disney com.hbo com.wbd com.amazon.avod com.cbs com.peacocktv com.crunchyroll"
                + " com.plexapp com.roku com.tubitv tv.pluto com.apple.atve com.google.android.videos tv.twitch tv.trakt com.imdb"
                + " com.kanopy com.fandango com.ticketmaster com.stubhub com.seatgeek com.eventbrite com.vudu com.espn"
                + " com.google.android.apps.chromecast.tv org.jellyfin com.letterboxd");
        known(MEDIA, "com.google.android.youtube app.morphe.android.youtube app.revanced.android.youtube com.google.android.apps.youtube.creator"
                + " org.videolan com.mxtech org.schabi.newpipe com.vimeo com.sec.android.app.vepreload com.streamlabs");
        known(NAVIGATION, "com.google.android.apps.maps com.waze com.ubercab me.lyft com.citymapper com.thetransitapp com.here"
                + " org.ungoogled.android.apps.maps net.osmand app.organicmaps app.comaps com.mapquest com.alltrails com.chargepoint"
                + " com.xatori com.gasbuddy com.parkwhiz com.spothero com.google.android.apps.nbu.maps com.groundspeak com.onxmaps");
        known(TRAVEL, "com.airbnb com.booking com.expedia com.tripadvisor com.kayak com.hopper com.vrbo com.southwest com.delta"
                + " com.united com.aa.android com.flightradar24 com.flightradar24free com.flightaware com.wanderlog com.hilton com.marriott com.amtrak"
                + " com.greyhound com.turo com.ioverlander fr.tramb com.recreation com.thedyrt com.camparound com.hotels com.getaround");
        known(SHOPPING, "com.amazon.mshop com.ebay com.etsy com.walmart com.target com.alibaba com.aliexpress com.contextlogic.wish"
                + " com.einnovation.temu com.zzkko com.bestbuy com.homedepot com.lowes com.costco com.kroger com.instacart"
                + " com.dd.doordash com.ubercab.eats com.grubhub com.postmates com.shopify com.shopify.arrive com.offerup"
                + " com.facebook.marketplace com.mcdonalds com.starbucks com.chickfila com.tacobell com.wendys com.arbys com.yum"
                + " com.dominospizza com.subway com.burgerking com.chipotle com.dunkinbrands com.usablenet.mobile.walgreen com.cvs"
                + " com.fetchrewards com.upside com.ibotta com.rakuten com.groupon com.ikea com.nike com.sephora com.wayfair"
                + " com.poshmark com.mercariapp com.depop com.gap com.macys com.kohls com.wawa com.sheetz com.sevenelevent");
        known(FINANCE, "com.paypal com.venmo com.squareup.cash com.google.android.apps.walletnfcrel com.samsung.android.spay"
                + " com.robinhood com.coinbase com.chase com.wf com.bankofamerica com.infonow com.citi com.capitalone com.usbank com.pnc"
                + " com.americanexpress com.discoverfinancial com.zellepay com.creditkarma com.experian com.equifax com.transunion"
                + " com.truebill com.mint com.ynab com.fidelity com.schwab com.vanguard com.affirm com.afterpaymobile com.myklarnamobile"
                + " com.quadpay com.sofi com.chime com.onefinance com.stripe.link com.revolut com.transferwise com.moneylion com.dave"
                + " com.statefarm com.geico com.progressive com.intuit com.acorns com.binance com.kraken com.branchapp");
        known(BUSINESS, "com.indeed com.workwhilejobs com.instaworkmobile com.ubercab.driver com.doordash.driverapp com.roadie.drive"
                + " com.lyft.android.driver com.squareup com.shopify.mobile com.glassdoor com.upwork com.fiverr com.adp com.workday"
                + " com.salesforce com.calendly com.docusign com.concur com.gusto com.homebase com.amazon.rabbit com.taskrabbit");
        known(FITNESS, "com.google.android.apps.fitness com.fitbit com.strava com.myfitnesspal com.garmin com.sec.android.app.shealth"
                + " com.samsung.android.shealthmonitor com.calm com.getsomeheadspace com.peloton com.nike.ntc com.nike.plusgps"
                + " com.urbandroid.sleep com.urbandroid.lifewatch com.urbandroid.mind com.withings com.whoop com.ouraring com.cigna"
                + " com.uhc com.cvs.launchers com.goodrx com.zocdoc com.epic.patientengagement com.healthy com.noom com.loseit com.flo");
        known(READING, "com.amazon.kindle com.audible com.google.android.apps.books com.overdrive com.medium com.nytimes com.cnn bbc"
                + " com.google.android.apps.magazines com.guardian flipboard com.devhd.feedly com.goodreads com.scribd com.wattpad"
                + " com.washingtonpost org.wikipedia com.foxnews com.apnews com.reuters com.checkitt net.smartlauncher.beakynews"
                + " com.simon.harmonichackernews com.marvel com.viz com.newsbreak sp0n.citizen com.instapaper com.ideashower.readitlater");
        known(EDUCATION, "com.duolingo org.khanacademy com.coursera org.coursera com.udemy com.quizlet com.photomath com.google.android.apps.classroom"
                + " com.instructure com.babbel com.memrise com.brilliant org.edx com.ted com.vitotechnology com.wonder com.noctuasoftware");
        known(WEATHER, "com.accuweather com.weather com.wunderground com.windyty co.windyapp com.acmeaom cz.ackee.ventusky"
                + " com.basevelocity.radarscope aplicacion.tiempo mobi.lockdown.weather org.breezyweather com.helloweatherapp"
                + " com.apalon.weatherradar com.sec.android.daemonapp com.marotidev.overmorrow widget.dd.com.overdrop gov.nws");
        known(PRODUCTIVITY, "com.google.android.apps.docs com.google.android.keep com.google.android.apps.tasks com.google.android.calendar"
                + " app.morphe.android.apps.docs com.microsoft.office com.microsoft.skydrive com.microsoft.todos com.microsoft.onenote"
                + " com.dropbox notion.id com.cron.calendar md.obsidian com.todoist com.ticktick com.anydo com.evernote com.trello"
                + " com.asana com.atlassian app.linear com.adobe.reader com.openai.chatgpt com.anthropic com.google.android.apps.bard"
                + " com.google.android.apps.labs.language.tailwind ai.x.grok ai.perplexity com.microsoft.copilot com.github.android"
                + " com.intsig.camscanner com.samsung.android.app.notes com.samsung.android.calendar com.samsung.android.app.reminder"
                + " com.box com.airtable com.figma me.proton.android.drive com.google.android.apps.subscriptions org.tasks");
        known(INTERNET, "com.android.chrome org.mozilla com.sec.android.app.sbrowser com.brave com.microsoft.emmx com.opera com.duckduckgo"
                + " com.vivaldi com.kiwibrowser org.torproject com.google.android.googlequicksearchbox com.chrome org.chromium.chrome"
                + " org.cromite idm.internet.download.manager com.bittorrent org.qbittorrent com.speedify com.nordvpn com.expressvpn"
                + " ch.protonvpn com.cloudflare.onedotonedotonedotone com.wireguard com.tailscale net.mullvad fe.linksheet");
        known(GAMES, "com.valvesoftware com.microsoft.xboxone com.microsoft.xcloud com.playstation com.scee com.nintendo com.epicgames"
                + " com.roblox com.mojang com.google.android.play.games com.samsung.android.game com.gog org.libretro org.dolphinemu"
                + " com.supercell com.king com.rovio com.ea.game com.nianticlabs org.ppsspp com.geforcenow");
        known(SETTINGS, "com.android.settings com.samsung.android.lool com.samsung.android.forest com.sec.android.easymover"
                + " com.samsung.android.scloud com.samsung.android.app.watchmanager com.samsung.android.voc com.samsung.android.app.tips"
                + " com.samsung.android.app.find com.samsung.android.mdx com.samsung.android.app.routines com.samsung.android.app.goodcatch"
                + " com.google.android.apps.wellbeing com.google.android.gms com.samsung.android.displayassistant"
                + " com.samsung.android.app.routineplus com.google.android.apps.adm");
        known(UTILITY, "com.termux com.android.vending com.sec.android.app.samsungapps com.google.android.calculator"
                + " com.google.android.deskclock com.google.android.apps.nbu.files com.google.android.apps.translate"
                + " com.google.android.apps.credentialmanager com.azure.authenticator com.google.android.apps.authenticator2"
                + " com.sec.android.app.clockpackage com.sec.android.app.myfiles com.sec.android.app.popupcalculator"
                + " com.sec.android.app.voicenote com.samsung.android.oneconnect com.google.android.apps.chromecast.app"
                + " com.x8bit.bitwarden com.agilebits com.lastpass com.dashlane com.google.ar.lens com.samsung.android.bixby"
                + " net.dinglisch.android.taskerm com.joaomgcd org.fdroid com.looker.droidify com.aurora.store com.topjohnwu.magisk"
                + " moe.shizuku af.shizuku com.rosan.dhizuku me.weishu.kernelsu com.teslacoilsw.notifier org.zwanoo.android.speedtest"
                + " com.google.audio.hearing com.google.android.marvin");
        known(CUSTOMIZE, "com.samsung.android.goodlock com.samsung.android.themestore com.samsung.android.themedesigner"
                + " com.samsung.android.sidegesturepad com.samsung.android.soundassistant com.samsung.android.pentastic"
                + " com.samsung.systemui org.kustom com.teslacoilsw.launcher com.actionlauncher bitpit.launcher ginlemon"
                + " com.microsoft.launcher com.google.android.apps.wallpaper app.lawnchair com.google.android.inputmethod"
                + " com.touchtype com.drdisagree com.samsung.android.wonderland");
        known(LIFESTYLE, "com.zillow com.redfin com.trulia com.apartments com.yelp com.opentable com.resy com.allrecipes com.foodient"
                + " com.ancestry com.petco com.chewy com.sherwin com.houzz");

        words(GAMES, "game gaming arcade puzzle chess sudoku solitaire rpg shooter casino emulator minecraft crossword wordle");
        words(CAMERA, "camera photo photography gallery portrait selfie collage image picture lens raw");
        words(MUSIC, "music musician song lyric podcast radio audio piano guitar equalizer midi synth drum album playlist tuner"
                + " spotify deezer tidal volume karaoke metronome mp3 flac");
        words(NAVIGATION, "map gps navigation navigator transit compass directions traffic parking route trail bus train waypoint"
                + " mapbox osm geocaching rideshare");
        words(TRAVEL, "travel flight hotel airline trip booking camping camp hostel itinerary airport roadtrip rv");
        words(FINANCE, "bank banking finance financial money budget wallet crypto bitcoin invest investing investment stock"
                + " expense tax insurance credit loan payment mortgage trading cash");
        words(SHOPPING, "shop shopping coupon deal grocery receipt order ordering pizza burger restaurant delivery outlet");
        words(BUSINESS, "business job hiring payroll invoice crm shift gig resume recruiter freelance");
        words(FITNESS, "fitness health workout gym yoga sleep diet calorie medical doctor pharmacy meditation running runner"
                + " exercise nutrition steps wellness wellbeing caffeine habit detox lifewatch");
        words(READING, "news book ebook reader rss feed magazine manga comic novel article wiki headline library hacker");
        words(EDUCATION, "learn learning study education school course quiz language math tutor university flashcard astronomy"
                + " codelab");
        words(WEATHER, "weather forecast radar meteo rain temperature hurricane storm wind barometer");
        words(SOCIAL, "social dating community friends");
        words(PHONE, "phone dialer sms mms call message messaging messenger chat voicemail mail email contacts inbox"
                + " callrecorder");
        words(INTERNET, "browser internet web torrent download vpn dns firefox chrome adblock firewall");
        words(ENTERTAIN, "movie tv streaming cinema theater anime show ticket concert");
        words(MEDIA, "video youtube player recorder");
        words(PRODUCTIVITY, "note notes todo task calendar reminder planner office docs document sheet pdf scanner memo agenda"
                + " journal kanban drive whiteboard");
        words(UTILITY, "file filemanager fileexplorer explorer calculator clock timer alarm flashlight battery cleaner backup"
                + " authenticator password terminal ssh root adb shizuku logcat installer install apk uninstall permission monitor"
                + " cpu translate translator converter calculator automation tool toolkit utility clipboard qr barcode wifi"
                + " bluetooth network speedtest microg logs doze debloat appmanager taskmanager sysinfo zip archive store fdroid"
                + " droidify updater wearos mesh recents app apps appdash manager firmware kernel nfc exploit activitylauncher");
        words(SETTINGS, "settings setting configuration accessibility notification systemui systemuituner tweak tweaker device");
        words(CUSTOMIZE, "launcher icon iconpack wallpaper theme themer widget widgets keyboard font homescreen lockscreen"
                + " watchface dynamicisland island statusbar edge overlay dynamicspot amoled skin ringtone kwgt kustom homepage darkmode"
                + " monet customization personalization arcticons");
    }
}
