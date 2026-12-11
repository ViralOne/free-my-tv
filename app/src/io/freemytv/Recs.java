package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Shader;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Home screen picks ("This morning / afternoon / tonight"): what's trending this week plus recent releases, only from
 * the streaming apps installed on the TV (Netflix, Prime Video, Disney+, Max, Apple TV, Okko, Hulu, Paramount+, Peacock,
 * Globoplay...), via TMDB (an open movie database that knows what streams where in each country). 3 per hour, or up to 6 (Home Settings).
 * "Watch" opens the service's app.
 *
 * Each person uses their own free TMDB key: given on the TV (Home Settings > TMDB key, which the APK on GitHub's
 * releases needs), else config.properties' "tmdb_key", built into the app. It never goes to the log.
 */
final class Recs {
    static final class Pick {
        int id;
        String kind;            // "movie" or "tv"
        String title, backdrop, poster, meta = "", app, pkg;   // poster: the portrait image of the narrow cards
        String netflixId;       // Netflix's id for the title (from Wikidata), so OK opens it there, not Netflix's home
        String banner;          // a landscape picture for the card when it widens (anime: AniList's banner)
        String logo;            // TMDB's title logo (transparent PNG), drawn on the widened card's picture
        String synopsis;        // anime: the story, on the widened card next to the cover
        Object layout;          // the story laid out for the card (HomeView's StaticLayout), and for what width
        float layoutFor;
        float progress;         // how much you've watched, 0 to 1 (Jellyfin), for the bar on the card
        String detail;          // the line under a widened card (details and what OK opens), set with the rows
        boolean netflixChecked; // asked Wikidata already (it doesn't know every title)
        // The title and details shortened to fit a card, cached (shortening on every frame of a scroll made it stutter)
        final String[] fit = new String[3];
        final float[] fitFor = new float[3];
        String link;            // opens the title in its app (looked up with Watchmode), or null: the app's home
        String servicePkg;      // open_in_stremio/-_nuvio/-_lampa: the TV's own app it streams on (pkg is then the opener's)
        String tag;             // Trakt: "Up next: S2 E5", "On your watchlist"…, first in the meta; else null
        int mine;               // Trakt: PROGRESS, LIKED (watchlist, recommended) or 0 (TMDB's)
        boolean detailed;
        // Your own servers ("jellyfin" and "anime" kinds): the Jellyfin item to open in Wholphin (null: not in the
        // library), and the image: a path on the Jellyfin server or a full https address (Hikari's AniList covers)
        String itemId, itemType, seriesId, seasonId, image;
        String posterImage;     // your own server's upright poster (Jellyfin's Primary; the show's for an episode)
        int season = -1, episode = -1;
        // The row the title belongs to (TRENDING, NEW, EVERYWHERE; Hikari.WATCHING...), and the episode OK plays
        // (anime you're watching; null: opens the show)
        String section, playId;
        long positionMs;
        java.io.File photo;     // one of your own photos (Photos): no title, no caption
    }

    interface Listener {
        void onRecs();
        /** A poster finished loading: only the rows need redrawing (the lists didn't change). */
        default void onPoster() { onRecs(); }
    }

    // TMDB's own mirror of api.themoviedb.org, on the images' domain: some ISPs block the other name (Jio, #327)
    private static final String API = "https://api.tmdb.org/3";
    /** The most cards per tab and hour (Prefs.cards() picks how many, 3 by default); the home screen shows 3 at a time and scrolls. */
    static final int MAX_CARDS = 12;

    /** The backdrops: on a 720p UI, TMDB's 1280-wide copy shows the same and is lighter to download and decode. */
    // TMDB's 1280-wide copy: the cards are at most 1092 wide and the background is blurred, so the original (up to 4K,
    // several MB) only made the first start slow to download and decode.
    private static final String IMAGES = "https://image.tmdb.org/t/p/w1280";
    private static final String POSTERS = "https://image.tmdb.org/t/p/w500";
    /** TMDB's Animation genre (movies and shows: cartoons and anime), left out with Picks > Cartoons and anime off. */
    private static final int ANIMATION = 16;
    private static final String IMAGES_SMALL = "https://image.tmdb.org/t/p/w780", IMAGES_POSTER = "https://image.tmdb.org/t/p/w500";
    private static final long LIST_EVERY = 6 * 3600_000L;
    /** How often Trakt is asked whether the account changed (marked watched, the watchlist): one small request. */
    private static final long TRAKT_EVERY = 10 * 60_000L;
    /** Bump when what is saved for each title changes (the saved list is discarded and fetched again). */
    private static final int CACHE_VERSION = 8;   // 6: lists of up to POOL + TRAKT_MAX; 8: with our own fields
    /** TMDB's titles in the list (trending, then the new releases), as on main. */
    private static final int POOL = 24;
    /** Trakt's titles in the list: about what the tabs show of them (now(): up to 2 in 5 in progress, 3 in 5 liked). */
    private static final int TRAKT_MAX = 6;   // what the tabs showed of them before up to 12 picks per tab
    /** By subscription, with ads (Pluto TV) or free: never rent or buy. */
    private static final String WATCH_TYPES = "flatrate%7Cads%7Cfree";
    /** Images kept on disk: a backdrop and a poster for every title the list can hold. */
    private static final int FILES = 2 * (POOL + TRAKT_MAX);
    /** Pick.mine: what they're in the middle of, and what they'd like (watchlist, Trakt's recommendations). */
    private static final int PROGRESS = 1, LIKED = 2;
    private static final int MANHA = 0, TARDE = 1, NOITE = 2;
    /** Service name on TMDB (part of the name, lowercase) → TV app (HomeApps key, package). */
    private static final String[][] SERVICES = {
        {"netflix", "netflix", "com.netflix.ninja"},
        {"prime video", "prime", "com.amazon.amazonvideo.livingroom"},
        {"prime video", "prime", "com.amazon.firebat"},
        {"prime video", "prime", "com.amazon.avod"},
        {"disney", "disney", "com.disney.disneyplus"},
        {"hulu", "hulu", "com.hulu.livingroomplus"},
        {"hulu", "hulu", "com.hulu.plus"},
        {"paramount", "paramount", "com.cbs.ott"},
        {"paramount", "paramount", "com.cbs.ca"},      // Paramount+ outside the US (a Sony in the UK; Canada)
        {"peacock", "peacock", "com.peacocktv.peacockandroid"},
        {"peacock", "peacock", "com.peacock.peacockfiretv"},
        {"globoplay", "globoplay", "com.globo.globotv"},
        {"max", "max", "com.wbd.stream"},
        {"max", "max", "com.hbo.hbonow"},
        {"apple tv", "appletv", "com.apple.atve.androidtv.appletv"},
        {"apple tv", "appletv", "com.apple.atve.sony.appletv"},   // Sony's own build
        {"apple tv", "appletv", "com.apple.atve.amazon.appletv"},
        {"hotstar", "hotstar", "in.startv.hotstar"},   // TMDB: "JioHotstar" (earlier "Disney Plus Hotstar")
        {"crunchyroll", "crunchyroll", "com.crunchyroll.crunchyroid"},
        // France and Germany. TMDB: "Animation Digital Network"; its "Anime Digital Network Amazon Channel" is Prime's.
        {"animation digital network", "adn", "fr.anidn"},
        {"now tv", "now", "com.bskyb.nowtv.beta"},     // UK: Sky's NOW (TMDB: "Now TV", "Now TV Cinema")
        {"oneplay", "oneplay", "net.cme.voyo.cz.tvapp"},    // Czechia: Voyo and O2 TV became Oneplay, same app
        // Germany (TMDB's watch providers for DE)
        {"ard mediathek", "ard", "de.swr.avp.ard.tv"},
        {"zdf", "zdf", "com.zdf.android.mediathek"},
        {"arte", "arte", "tv.arte.plus7"},
        {"joyn", "joyn", "de.prosiebensat1digital.seventv"},   // TMDB: "Joyn" and "Joyn Plus", same app
        {"rtl+", "rtl", "de.rtli.tvnow"},
        {"wow", "wow", "de.sky.online"},                       // Sky's WOW (was Sky Ticket)
        {"magenta", "magenta", "de.telekom.magentatv.tv"},     // TMDB: "MagentaTV" and "Magenta TV+"
        // Russia (TMDB's watch providers for RU)
        {"okko", "okko", "ru.more.play"},
        {"kinopoisk", "kinopoisk", "ru.kinopoisk.tv"},
        {"kinopoisk", "kinopoisk", "ru.kinopoisk.yandex.tv"},   // Yandex TV's build
        {"premier", "premier", "gpm.tnt_premier"},
        {"amediateka", "amediateka", "ru.amediateka"},
        {"more tv", "wink", "ru.rt.video.app.tv"},   // TMDB: "More TV" (more.tv is part of Rostelecom's Wink now)
    };
    /** Services matched by their whole name, where a part would catch another: "WOW Presents Plus", "Belas Artes à La Carte". */
    private static final Set<String> WHOLE_NAME = new HashSet<>(Arrays.asList("wow", "arte"));
    /**
     * With open_in_stremio=true and Stremio on the TV: a pick from one of the TV's apps opens on its page in Stremio
     * (stremio:///detail/<type>/<imdb id>) instead of in that app. Only an Open in: what is picked doesn't change.
     */
    private static final String STREMIO = "com.stremio.one";
    /**
     * Nuvio (open_in_nuvio): the release APK and Google Play's, the same app. It takes nuvio://tmdb/<type>/<tmdb id>
     * (its DeepLinkParser), not the stremio:// page above, which it reads only for addon installs. Asked before Stremio:
     * with both apps on the TV, Nuvio opens.
     */
    private static final String[] NUVIO = {"com.nuvio.tv", "com.nuvio.app"};
    /**
     * Lampa (open_in_lampa, #525): its manifest takes the title's address on themoviedb.org
     * (https://www.themoviedb.org/<movie|tv>/<tmdb id>) and opens its own card for it, so it needs no IMDb id. Nothing
     * is fetched from that address here: it only travels in the intent. Asked after Nuvio and before Stremio.
     */
    private static final String LAMPA = "top.rootu.lampa";
    private static final Map<String, String> SERVICE_NAME = new HashMap<>();
    static {
        SERVICE_NAME.put("stremio", "Stremio");
        SERVICE_NAME.put("nuvio", "Nuvio");
        SERVICE_NAME.put("lampa", "Lampa");
        SERVICE_NAME.put("netflix", "Netflix");
        SERVICE_NAME.put(Jellyfin.KIND, "Wholphin");
        SERVICE_NAME.put("prime", "Prime Video");
        SERVICE_NAME.put("disney", "Disney+");
        SERVICE_NAME.put("hulu", "Hulu");
        SERVICE_NAME.put("paramount", "Paramount+");
        SERVICE_NAME.put("peacock", "Peacock");
        SERVICE_NAME.put("globoplay", "Globoplay");
        SERVICE_NAME.put("max", "Max");
        SERVICE_NAME.put("appletv", "Apple TV");
        SERVICE_NAME.put("hotstar", "JioHotstar");
        SERVICE_NAME.put("okko", "Okko");
        SERVICE_NAME.put("crunchyroll", "Crunchyroll");
        SERVICE_NAME.put("adn", "ADN");
        SERVICE_NAME.put("now", "NOW");
        SERVICE_NAME.put("oneplay", "Oneplay");
        SERVICE_NAME.put("ard", "ARD Mediathek");
        SERVICE_NAME.put("zdf", "ZDF");
        SERVICE_NAME.put("arte", "ARTE");
        SERVICE_NAME.put("joyn", "Joyn");
        SERVICE_NAME.put("rtl", "RTL+");
        SERVICE_NAME.put("wow", "WOW");
        SERVICE_NAME.put("magenta", "MagentaTV");
        SERVICE_NAME.put("kinopoisk", "Кинопоиск");
        SERVICE_NAME.put("premier", "Premier");
        SERVICE_NAME.put("amediateka", "Амедиатека");
        SERVICE_NAME.put("wink", "Wink");
        SERVICE_NAME.put("plex", "Plex");
    }
    /** Country for "what streams where" (config.properties "tmdb_region", e.g. US, GB, BR). */
    static final String REGION = Place.region();
    /** The errors the settings say in words: TMDB lists none of the TV's apps in REGION, or the TV has none we know. */
    static final String NO_APPS = "none of the TV's streaming services are on TMDB";
    static final String NO_KNOWN_APPS = "none of the TV's streaming apps can give picks";

    private static Recs instance;

    static synchronized Recs get(Context c) {
        if (instance == null) instance = new Recs(c.getApplicationContext());
        return instance;
    }

    /** A narrow card's portrait and its shader: the shader holds the bitmap, so they leave together. */
    static final class Poster {
        final Bitmap bitmap;
        final BitmapShader shader;

        Poster(Bitmap bitmap) {
            this.bitmap = bitmap;
            shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        }
    }

    private final Context context;
    private final SharedPreferences cache;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    // The cards' pictures, apart from the lists: on a first start the list task fetches every title's details first,
    // and the cards on screen shouldn't wait behind it.
    private final ExecutorService imageIo = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<String, Poster> posters = new LinkedHashMap<>();   // narrow-card portraits, same keys as images
    private final Map<String, Backdrop> images = new LinkedHashMap<>(16, 0.75f, true);   // this hour's, built and ready to draw
    private final java.util.Set<String> pending = new java.util.HashSet<>();
    private volatile List<Pick> picks = new ArrayList<>();
    private volatile int period = -1;
    private volatile long listAt;
    private volatile boolean fetching;
    private volatile String error = "";
    private volatile int blur = 1;      // Prefs.blur() when the images were built
    private volatile boolean light;     // light design: builds only the cards (all three tabs' cards fit in memory)
    private volatile long failedAt, keyStamp, traktStamp, linkRetryAt;
    private volatile String listLanguage = "";   // language used for the saved titles, genres and texts
    /** Lists from your own servers, by kind (Jellyfin's "Continue", Hikari's anime), each refreshed on its own. */
    private final Map<String, List<Pick>> own = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> ownAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> ownFor = new java.util.concurrent.ConcurrentHashMap<>();  // what it was fetched for
    private final java.util.Set<String> ownFetching = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private interface Fetch { List<Pick> run(int max) throws Exception; }
    /** Most cards in a row (the home screen's first row and each row below it). */
    static final int MAX_OWN = 12;
    /** First-row cards whose pictures are made ahead: the ones on screen (a wide one and about three tall) and the next. */
    static final int CARDS_READY = 5;
    /** TMDB rows: trending on your apps, new on your apps, and trending but on none of them (Jellyfin or Jellyseerr). */
    static final String TRENDING = "trending", NEW = "new", EVERYWHERE = "everywhere";
    /** Poster size for the rows below the first (the focused size, so it stays sharp). */
    static final int POSTER_W = 268, POSTER_H = 402;
    /** Posters kept ready (GPU, ~430 KB each): the ones that fit on screen, plus a few. */
    private static final int MAX_POSTERS = 28;   // three rows of up to 8 on screen, plus a few
    /** The landscape picture of a card widened by focus (720 × 405, ~1.1 MB): only the focused one and its neighbors. */
    static final int STILL_W = 720, STILL_H = 405;
    private static final int MAX_STILLS = 3;
    private final Map<String, Bitmap> stills = new LinkedHashMap<>(16, 0.75f, true);
    private final java.util.Set<String> stillPending = new java.util.HashSet<>();
    private final Map<String, Bitmap> blurs = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, Bitmap> logos = new LinkedHashMap<>(16, 0.75f, true);
    private final java.util.Set<String> logoPending = new java.util.HashSet<>();
    // Three at a time: the rows' posters, the widened cards' pictures and logos arrive together on a first start.
    private final ExecutorService posterIo = Executors.newFixedThreadPool(3);
    /** Your own servers' lists (Jellyfin, Hikari: Hikari can take many seconds), apart from the pictures' queue. */
    private final ExecutorService ownIo = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> rowPosters = new LinkedHashMap<>(64, 0.75f, true);   // the rows' posters, least recently drawn first
    private final java.util.Set<String> posterPending = new java.util.HashSet<>();
    /** Your Jellyfin library by TMDB id ("movie:603", "tv:1399" → "item id/Movie"), for opening titles in Wholphin. */
    private volatile Map<String, String> library = new HashMap<>();
    private volatile long libraryAt;
    private volatile String traktActivity = "";  // Trakt's last change when the picks were fetched
    private volatile long traktCheckedAt;

    private Recs(Context c) {
        context = c;
        cache = c.getSharedPreferences("recs", Context.MODE_PRIVATE);
        byName = readByName(c);
        if (cache.getInt("version", 0) != CACHE_VERSION) cache.edit().clear().putInt("version", CACHE_VERSION).apply();
        try {
            String saved = cache.getString("picks", null);
            if (saved != null) picks = parse(new JSONArray(saved));
            period = cache.getInt("period", -1);
            listAt = cache.getLong("listAt", 0);
            listLanguage = cache.getString("language", cache.getBoolean("english", false) ? "en" : "pt");
            keyStamp = cache.getLong("keyStamp", 0);
            for (String kind : new String[] {Jellyfin.KIND, Hikari.KIND}) {
                String list = cache.getString(kind, null);
                if (list != null) own.put(kind, Jellyfin.parse(new JSONArray(list)));
            }
            traktStamp = cache.getLong("traktStamp", 0);
            traktActivity = cache.getString("traktActivity", "");
        } catch (Exception ignored) {
        }
        // Right after the TV starts, the first fetch runs before the Wi-Fi is up and fails, which would hold the old
        // picks for the 10 minutes after a failure: as soon as the network comes, try again.
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm != null) cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    if (failedAt == 0) return;
                    failedAt = 0;   // the next screen to show fetches at once
                    main.postDelayed(() -> {
                        if (listeners.isEmpty()) return;   // nothing showing: no downloads under another app
                        AppLog.w("recommendations: network up, fetching again");
                        refreshIfStale();
                    }, 2000);   // the routes and DNS settle just after
                }
            });
        } catch (RuntimeException e) {
            AppLog.w("recommendations: no network callback: " + e.getMessage());
        }
    }

    void addListener(Listener l) { if (!listeners.contains(l)) listeners.add(l); }
    void removeListener(Listener l) { listeners.remove(l); }

    static boolean hasKey(Context c) {
        return !key().isEmpty();
    }

    private static volatile String cachedKey = "";
    private static volatile int keyVersion = -1;

    /**
     * The key given on the TV, else the one built in from config.properties ("" for neither). The home screen asks
     * while drawing: read again only when a setting changed (Prefs.version).
     */
    static String key() {
        int version = Prefs.version;
        if (version != keyVersion) {
            String given = Prefs.tmdbKey();
            cachedKey = given.isEmpty() ? Config.TMDB_KEY.trim() : given;
            keyVersion = version;
        }
        return cachedKey;
    }

    private static volatile String cachedWatchmodeKey = "";
    private static volatile int watchmodeKeyVersion = -1;

    /** The Watchmode key given on the TV, else the one built in from config.properties. Asked while drawing, as key(). */
    static String watchmodeKey() {
        int version = Prefs.version;
        if (version != watchmodeKeyVersion) {
            String given = Prefs.watchmodeKey();
            cachedWatchmodeKey = given.isEmpty() ? Config.WATCHMODE_KEY.trim() : given;
            watchmodeKeyVersion = version;
        }
        return cachedWatchmodeKey;
    }

    /**
     * A key as pasted (spaces, line breaks taken out), or "" when it can't be one: an API key (32 hex digits) or an API
     * Read Access Token (a JWT, "eyJ…").
     */
    static String cleanKey(String pasted) {
        String key = pasted == null ? "" : pasted.replaceAll("\\s+", "");
        return key.matches("[A-Za-z0-9._-]{16,1024}") ? key : "";
    }

    /** Asks TMDB whether a key works, before it's saved: null if it does, else why not, for the screen. Never logged. */
    static String checkKey(String key) {
        try {
            request("/configuration", key);
            return null;
        } catch (IOException e) {
            if (REJECTED.equals(e.getMessage())) return Ui.tr("TMDB refused this key.");
            return Ui.trf("Couldn't reach TMDB: {error}", "error", e.getMessage() == null ? e.toString() : e.getMessage());
        } catch (org.json.JSONException e) {
            return Ui.trf("Couldn't reach TMDB: {error}", "error", e.getMessage());
        } catch (RuntimeException e) {   // never out of KeyPage's thread (the watchdog counts it); the name only: no header value
            return Ui.trf("Couldn't reach TMDB: {error}", "error", e.getClass().getSimpleName());
        }
    }

    /** Asks Watchmode whether a key works, before it's saved: null if it does, else why not. The key is in the URL: only our own message or the error's name. */
    static String checkWatchmodeKey(String key) {
        try {
            watchmode("/status/", key);
            return null;
        } catch (IOException | RuntimeException e) {
            String message = String.valueOf(e.getMessage());
            if ("Watchmode returned HTTP 401".equals(message)) return Ui.tr("Watchmode refused this key.");
            return Ui.trf("Couldn't reach Watchmode: {error}", "error", message.startsWith("Watchmode returned") ? message : e.getClass().getSimpleName());
        }
    }

    /** Last fetch, for the settings screen: {count, error, at}. Written by the home screen (another process). */
    static JSONObject status(Context c) {
        File f = new File(c.getFilesDir(), "recs-status.json");
        if (!f.exists() || !hasKey(c)) return new JSONObject();
        try (FileInputStream in = new FileInputStream(f)) {
            return new JSONObject(read(in));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void writeStatus() {
        try (FileOutputStream out = new FileOutputStream(new File(context.getFilesDir(), "recs-status.json"))) {
            out.write(new JSONObject().put("count", picks.size()).put("error", error).put("at", System.currentTimeMillis())
                    .toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    String error() { return error; }

    static String periodLabel() {
        int p = period(System.currentTimeMillis());
        return p == MANHA ? Ui.tr("THIS MORNING") : p == TARDE ? Ui.tr("THIS AFTERNOON") : Ui.tr("TONIGHT");
    }

    private static int period(long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return hour >= 5 && hour < 12 ? MANHA : hour >= 12 && hour < 18 ? TARDE : NOITE;
    }

    /** This hour's picks (the first is the featured one; the arrows switch to the others). */
    List<Pick> now() {
        return now(null);
    }

    /** This hour's Prefs.cards(), movies only ("movie") or shows only ("tv"); null = both (the home screen tabs). */
    List<Pick> now(String kind) {
        boolean continueTab = Jellyfin.KIND.equals(kind), anime = Hikari.KIND.equals(kind);
        if (continueTab || anime) {
            List<Pick> list = new ArrayList<>();
            // Without Wholphin, "Continue" has nothing to open; the anime cards still say what's airing.
            boolean on = continueTab ? Jellyfin.configured() && installed(Jellyfin.WHOLPHIN) : Hikari.configured();
            List<Pick> all = own.get(kind);
            if (!on || all == null) return list;
            if (continueTab) {
                list.addAll(all.subList(0, Math.min(all.size(), Prefs.cards())));
                return list;
            }
            // Anime: the first row is what you're watching; with nothing started, the first group there is.
            String first = all.isEmpty() ? null : all.get(0).section;
            for (Pick p : all) if (first != null && first.equals(p.section) && list.size() < Prefs.cards()) list.add(p);
            return list;
        }
        List<Pick> out = new ArrayList<>();
        if (!hasKey(context)) return out;    // no TMDB key: no recommendations
        List<Pick> progress = new ArrayList<>(), liked = new ArrayList<>(), list = new ArrayList<>();
        Map<String, Boolean> have = new HashMap<>();   // one look per app, not per title (this runs every 15 s)
        for (Pick p : picks) {
            if ((kind == null || kind.equals(p.kind))
                    && (!p.detailed || (p.pkg != null && have.computeIfAbsent(p.pkg, this::installed)
                    && (p.servicePkg == null || have.computeIfAbsent(p.servicePkg, this::installed))))) {   // app missing or switched off: skip
                (p.mine == PROGRESS ? progress : p.mine == LIKED ? liked : list).add(p);
            }
        }
        long hour = System.currentTimeMillis() / 3600_000L;
        // Trakt first: what they're in the middle of (as Trakt orders it), up to 2 in 5 cards, then their watchlist and
        // Trakt's recommendations, up to 3 in 5 with those; then TMDB's. A new set each hour; Trakt's fill the rest when
        // TMDB's run short. Never two from the same franchise ("Law & Order" and "Law & Order: Special…").
        int cards = Prefs.cards();
        java.util.Set<String> seen = new java.util.HashSet<>();
        take(out, seen, progress, 0, Math.max(1, cards * 2 / 5));
        take(out, seen, liked, hour * cards, Math.max(2, cards * 3 / 5));
        take(out, seen, list, hour * cards, cards);
        take(out, seen, progress, 0, cards);
        take(out, seen, liked, hour * cards, cards);
        return out;
    }

    /** Up to `max` in `out`, starting `start` into `from` (wrapping around), one per franchise. */
    private static void take(List<Pick> out, java.util.Set<String> seen, List<Pick> from, long start, int max) {
        boolean plex = false;
        for (Pick p : out) plex |= p.id < 0;
        for (int i = 0; i < from.size() && out.size() < max; i++) {
            Pick p = from.get((int) ((start + i) % from.size()));
            if (p.id < 0 && plex) continue;   // a Plex title is the surprise: one per tab, not the movie and the show together
            if (seen.add(franchise(p.title))) {
                out.add(p);
                plex |= p.id < 0;
            }
        }
    }

    /** "Law & Order: Special Victims Unit" → "law & order" (what comes before ":" or " - "). */
    private static String franchise(String title) {
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
        int cut = t.indexOf(':');
        if (cut < 0) cut = t.indexOf(" - ");
        return (cut > 0 ? t.substring(0, cut) : t).trim();
    }

    /**
     * A row below the first: the titles of `section` (of `kind`; null = movies and shows), without the ones in `skip`.
     * TMDB's: only what an app on the TV streams, except EVERYWHERE (what none of them has). Anime: Hikari's group.
     */
    List<Pick> row(String kind, String section, List<Pick> skip) {
        java.util.Set<String> shown = new java.util.HashSet<>();
        for (Pick p : skip) shown.add(key(p));
        List<Pick> out = new ArrayList<>();
        boolean anime = Hikari.KIND.equals(kind);
        List<Pick> from = anime ? own.get(Hikari.KIND) : picks;
        if (from == null || (anime && !Hikari.configured()) || (!anime && !hasKey(context))) return out;
        Map<String, Boolean> have = new HashMap<>();
        for (Pick p : from) {
            if (out.size() >= MAX_OWN) break;
            if (!section.equals(p.section) || shown.contains(key(p)) || (!anime && kind != null && !kind.equals(p.kind))) continue;
            if (!anime && !p.detailed) continue;
            boolean streams = p.pkg != null && have.computeIfAbsent(p.pkg, this::installed);
            if (!anime && (EVERYWHERE.equals(section) ? streams : !streams)) continue;
            out.add(p);
        }
        return out;
    }

    /** Titles requested from the TV, by Recs.key, with when (kept a week, until the server's lists catch up). */
    boolean requested(Pick p) {
        long at = cache.getLong("requested:" + key(p), 0);
        return at != 0 && System.currentTimeMillis() - at < 7 * 24 * 3600_000L;
    }

    /** After a request: remembered, and Hikari's list fetched again soon (it shows the request's state). */
    void markRequested(Pick p) {
        cache.edit().putLong("requested:" + key(p), System.currentTimeMillis()).apply();
        if (Hikari.KIND.equals(p.kind)) ownAt.remove(Hikari.KIND);
        notifyListeners();
    }

    /** The Jellyfin item for a TMDB title (movie or show) if it's in your library, else null. */
    String libraryItem(Pick p) {
        if (p == null || p.itemId != null || !("movie".equals(p.kind) || "tv".equals(p.kind))) return null;
        return library.get(p.kind + ":" + p.id);
    }

    /** Your library by TMDB id, every 10 minutes (the "In your library" check costs nothing on the UI thread). */
    private void refreshLibrary() {
        long now = System.currentTimeMillis();
        if (!Jellyfin.configured() || (now - libraryAt < 10 * 60_000L && now >= libraryAt)) return;
        libraryAt = now;
        posterIo.execute(() -> {
            try {
                Map<String, String> map = new HashMap<>();
                for (String[] item : Jellyfin.library()) {
                    if (!item[7].isEmpty()) {
                        map.put(("Movie".equals(item[8]) ? "movie:" : "tv:") + item[7], item[0] + "/" + item[8]);
                    }
                }
                library = map;
            } catch (Exception e) {
                AppLog.w("jellyfin library: " + e.getMessage());
            }
        });
    }

    /**
     * The title's poster for the smaller cards (cut from its image, already at the focused size), or null: loads it in
     * the background and notifies when ready. The MAX_POSTERS most recently drawn stay in memory (GPU).
     */
    Bitmap rowPoster(Pick p) {
        if (p == null || p.backdrop == null) return null;
        String key = rowPosterKey(p);
        synchronized (rowPosters) {
            Bitmap b = rowPosters.get(key);
            if (b != null) return b;
            if (!posterPending.add(key)) return null;
        }
        posterIo.execute(() -> {
            try {
                File f = rowPosterFile(p);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), bounds);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = 1;
                // Keep at least twice the poster's height before cutting (a 16:9 photo loses its sides).
                while (bounds.outHeight / (opts.inSampleSize * 2) >= POSTER_H * 2) opts.inSampleSize *= 2;
                Bitmap src = BitmapFactory.decodeFile(f.getPath(), opts);
                if (src == null) throw new IOException("unreadable image");
                float ratio = (float) POSTER_W / POSTER_H;
                int cw = Math.min(src.getWidth(), Math.round(src.getHeight() * ratio));
                int ch = Math.min(src.getHeight(), Math.round(cw / ratio));
                Bitmap cut = Bitmap.createBitmap(src, (src.getWidth() - cw) / 2, (src.getHeight() - ch) / 2, cw, ch);
                Bitmap out = Bitmap.createScaledBitmap(cut, POSTER_W, POSTER_H, true);
                if (cut != src && cut != out) cut.recycle();
                if (src != out) src.recycle();
                // A tiny copy, drawn stretched it reads as a blur: the anime's widened card's background.
                Bitmap tiny = Bitmap.createScaledBitmap(out, 12, 18, true);
                Bitmap gpu = Backdrop.gpu(out);
                synchronized (rowPosters) {
                    blurs.put(key, tiny);
                    while (blurs.size() > MAX_POSTERS) blurs.remove(blurs.keySet().iterator().next());
                    rowPosters.put(key, gpu);
                    while (rowPosters.size() > MAX_POSTERS) rowPosters.remove(rowPosters.keySet().iterator().next());
                }
                main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onPoster(); });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                AppLog.w("poster: " + e.getMessage());
            } finally {
                synchronized (rowPosters) { posterPending.remove(key); }
            }
        });
        return null;
    }

    /**
     * A smaller copy of the title's image for its poster (TMDB's 780-wide, Jellyfin's at 780), in its own folder of
     * up to 150, so the rows don't push the large images out.
     */
    /**
     * The title's landscape picture for its card when focus widens it, or null: loads it in the background (the
     * rows redraw when it's ready). TMDB's backdrop at 780, the anime's banner, else its cover.
     */
    Bitmap still(Pick p) {
        if (p == null || p.backdrop == null) return null;
        String key = "still" + p.backdrop.replace("/", "");
        synchronized (stills) {
            Bitmap b = stills.get(key);
            if (b != null) return b;
            if (!stillPending.add(key)) return null;
        }
        posterIo.execute(() -> {
            try {
                File dir = new File(context.getCacheDir(), "stills");
                File f = new File(dir, key);
                if (!f.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    String url = p.banner != null ? p.banner : p.image == null ? IMAGES_SMALL + p.backdrop : p.image;
                    HttpURLConnection c = url.startsWith("https://") ? (HttpURLConnection) new URL(url).openConnection()
                            : Jellyfin.open(url.replace("maxWidth=1920", "maxWidth=780"));
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(20000);
                    File part = new File(f.getPath() + ".part");
                    try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                        byte[] buffer = new byte[16384];
                        int n;
                        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                    } finally {
                        c.disconnect();
                    }
                    if (!part.renameTo(f)) throw new IOException("couldn't save the picture");
                    prune(dir, 40);
                }
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), bounds);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = 1;
                while (bounds.outWidth / (opts.inSampleSize * 2) >= STILL_W) opts.inSampleSize *= 2;
                Bitmap src = BitmapFactory.decodeFile(f.getPath(), opts);
                if (src == null) throw new IOException("unreadable picture");
                float ratio = (float) STILL_W / STILL_H;
                int cw = Math.min(src.getWidth(), Math.round(src.getHeight() * ratio));
                int ch = Math.min(src.getHeight(), Math.round(cw / ratio));
                Bitmap cut = Bitmap.createBitmap(src, (src.getWidth() - cw) / 2, (src.getHeight() - ch) / 2, cw, ch);
                Bitmap out = Bitmap.createScaledBitmap(cut, STILL_W, STILL_H, true);
                if (cut != src && cut != out) cut.recycle();
                if (src != out) src.recycle();
                Bitmap gpu = Backdrop.gpu(out);
                synchronized (stills) {
                    stills.put(key, gpu);
                    while (stills.size() > MAX_STILLS) stills.remove(stills.keySet().iterator().next());
                }
                main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onPoster(); });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                AppLog.w("still: " + e.getMessage());
            } finally {
                synchronized (stills) { stillPending.remove(key); }
            }
        });
        return null;
    }

    /** The poster's tiny copy (ready with the poster), or null. */
    Bitmap blur(Pick p) {
        if (p == null || p.backdrop == null) return null;
        synchronized (rowPosters) { return blurs.get(rowPosterKey(p)); }
    }

    /** The title's logo (TMDB's, 500 wide), or null: loads it in the background. */
    Bitmap logo(Pick p) {
        if (p == null || p.logo == null) return null;
        String key = "logo" + p.logo.replace("/", "");
        synchronized (logos) {
            Bitmap b = logos.get(key);
            if (b != null) return b;
            if (!logoPending.add(key)) return null;
        }
        posterIo.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("https://image.tmdb.org/t/p/w500" + p.logo).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(20000);
                Bitmap b;
                try (InputStream in = c.getInputStream()) {
                    b = BitmapFactory.decodeStream(in);
                } finally {
                    c.disconnect();
                }
                if (b == null) throw new IOException("unreadable logo");
                Bitmap gpu = Backdrop.gpu(b);
                synchronized (logos) {
                    logos.put(key, gpu);
                    while (logos.size() > MAX_STILLS) logos.remove(logos.keySet().iterator().next());
                }
                main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onPoster(); });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                AppLog.w("logo: " + e.getMessage());
            } finally {
                synchronized (logos) { logoPending.remove(key); }
            }
        });
        return null;
    }

    /** TMDB's real poster when it has one, else a cut of the title's image. */
    private static String rowPosterKey(Pick p) {
        return p.poster != null && !p.poster.isEmpty() ? "poster" + p.poster.replace("/", "")
                : p.posterImage != null ? "jp" + p.posterImage.replaceAll("[^A-Za-z0-9]", "") : p.backdrop.replace("/", "");
    }

    private File rowPosterFile(Pick p) throws IOException {
        File dir = new File(context.getCacheDir(), "posters");
        File f = new File(dir, rowPosterKey(p));
        if (f.exists()) return f;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        HttpURLConnection c = p.poster != null && !p.poster.isEmpty() ? (HttpURLConnection) new URL(IMAGES_POSTER + p.poster).openConnection()
                : p.posterImage != null ? Jellyfin.open(p.posterImage)
                : p.image == null ? (HttpURLConnection) new URL(IMAGES_SMALL + p.backdrop).openConnection()
                : p.image.startsWith("https://") ? (HttpURLConnection) new URL(p.image).openConnection()
                : Jellyfin.open(p.image.replace("maxWidth=1920", "maxWidth=780"));
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        File part = new File(f.getPath() + ".part");
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(f)) throw new IOException("couldn't save the poster");
        prune(dir, 150);
        return f;
    }

    /** Name of the service the pick is on ("Netflix"), or empty. */
    static String serviceName(Pick p) {
        return p == null || p.app == null ? "" : name(p.app);
    }

    /**
     * Services SERVICES doesn't know, found by name: a TMDB service in REGION named like a TV app ("Oldflix"). As SERVICES
     * rows {plain TMDB name, key = package, package, app name}, from the last list (recs-services.json, which the settings
     * read in another process). They start off in Picks from.
     */
    private static volatile List<String[]> byName = new ArrayList<>();

    /** Not by name: Plex's TMDB entry is its free catalogue, not the person's library (#135); YouTube would join on almost every TV. */
    private static final Set<String> NOT_BY_NAME = new HashSet<>(Arrays.asList("plex", "youtube"));

    /** hasTitles' answers for a day, by provider (only on `io`): a TV without the known services lists again every 10 minutes. */
    private final Map<Integer, Boolean> titlesKnown = new HashMap<>();
    private long titlesAt;

    private static String name(String key) {
        String known = SERVICE_NAME.get(key);
        if (known != null) return known;
        for (String[] s : byName) if (s[1].equals(key)) return s[3];
        return "";
    }

    /** "Oldflix" and "OLDFLIX", "Claro video" and "Claro Vídeo": compared without case, accents or punctuation, in any script. */
    static String plain(String name) {
        String n = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKD).replaceAll("\\p{M}", "");
        return n.toLowerCase(Locale.ROOT).replace("+", " plus").replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static List<String[]> readByName(Context c) {
        List<String[]> out = new ArrayList<>();
        try (FileInputStream in = new FileInputStream(new File(c.getFilesDir(), "recs-services.json"))) {
            JSONArray a = new JSONArray(read(in));
            for (int i = 0; i < a.length(); i++) {
                JSONArray s = a.getJSONArray(i);
                out.add(new String[] {s.getString(0), s.getString(1), s.getString(2), s.getString(3)});
            }
        } catch (Exception ignored) {   // none found yet
        }
        return out;
    }

    /** Through a temporary file per process (the screensaver has its own Recs on Android 11 to 12L): the settings read it. */
    private void writeByName(List<String[]> found) {
        JSONArray a = new JSONArray();
        for (String[] s : found) a.put(new JSONArray(Arrays.asList(s)));
        File tmp = new File(context.getFilesDir(), "recs-services." + android.os.Process.myPid() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(a.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(new File(context.getFilesDir(), "recs-services.json"));
    }

    /**
     * Whether a title's own list has the service by subscription, with ads or free. /discover alone can't say: it matches the service and
     * the type separately, so a store that only rents a title also comes back when someone else streams it.
     */
    private boolean hasTitles(int provider) {
        long now = System.currentTimeMillis();
        if (now - titlesAt > 24 * 3600_000L || now < titlesAt) {
            titlesKnown.clear();
            titlesAt = now;
        }
        Boolean known = titlesKnown.get(provider);
        if (known != null) return known;
        try {
            boolean found = false;
            for (String kind : new String[] {"movie", "tv"}) {
                JSONArray titles = get("/discover/" + kind + "?language=" + lang() + "&watch_region=" + REGION + "&with_watch_monetization_types=" + WATCH_TYPES
                        + "&include_adult=false&sort_by=popularity.desc&with_watch_providers=" + provider).getJSONArray("results");
                for (int i = 0; i < titles.length() && i < 5 && !found; i++) {
                    JSONObject br = get("/" + kind + "/" + titles.getJSONObject(i).getInt("id") + "/watch/providers?language=" + lang())
                            .getJSONObject("results").optJSONObject(REGION);
                    for (String type : new String[] {"flatrate", "ads", "free"}) {
                        JSONArray list = br == null ? null : br.optJSONArray(type);
                        for (int j = 0; list != null && j < list.length(); j++) found |= list.getJSONObject(j).optInt("provider_id") == provider;
                    }
                }
                if (found) break;
            }
            titlesKnown.put(provider, found);
            return found;
        } catch (Exception e) {   // not kept: the next list asks again
            AppLog.w("recs: titles of service " + provider + ": " + e.getMessage());
        }
        return false;
    }

    /** The pick's ready backdrop (or null: builds it in the background and notifies when it's ready). */
    Backdrop backdrop(Pick p) {
        if (p == null || p.backdrop == null) return null;
        final String key = p.backdrop;    // the details may swap the image midway
        synchronized (images) {
            Backdrop b = images.get(key);
            if (b != null) return b;
            if (!pending.add(key)) return null;
        }
        imageIo.execute(() -> {
            try {
                // Built for a blur (or a design) that changed meanwhile: again, since nobody else asks while it's pending.
                for (int tries = 0; tries < 3; tries++) if (loadImage(p)) break;
            } finally {
                synchronized (images) { pending.remove(key); }
            }
        });
        return null;
    }

    private boolean hasImage(Pick p) {
        return p.backdrop != null && imageFile(p).exists();
    }

    private File imageFile(Pick p) {
        return new File(new File(context.getCacheDir(), "recs"), p.backdrop.replace("/", ""));
    }

    /** With a key: fetches the list if stale or the time of day (morning/afternoon/night) changed; then the details. */
    void refreshIfStale() {
        refreshIfStale(60_000L);
    }

    /** Home is back from another app (Wholphin, say): Continue asked again now, so it shows where you stopped. */
    void resumed() {
        refreshIfStale(5_000L);
    }

    private void refreshIfStale(long jellyfinEvery) {
        String user = Prefs.jellyfinUser().toLowerCase(Locale.ROOT) + "/" + Prefs.cards();
        if (Jellyfin.configured()) refreshOwn(Jellyfin.KIND, user, jellyfinEvery, Jellyfin::fetch);
        if (Hikari.configured()) refreshOwn(Hikari.KIND, user, 15 * 60_000L, Hikari::fetch);
        refreshLibrary();
        if (!hasKey(context) || fetching) return;
        long now = System.currentTimeMillis();
        long stamp = sourceStamp();   // a new key, country, animation choice or installed streaming-app set refetches
        boolean newKey = stamp != keyStamp;
        // Signing in or out of Trakt fetches the list again, judged only in :home: the screensaver's process on Android
        // 11 to 12L has no Trakt, and must not take the saved list for another account's.
        long trakt = Trakt.available() ? Trakt.stamp(context) : traktStamp;
        boolean newTrakt = trakt != traktStamp;
        long sinceFail = now - failedAt;    // negative = the clock went back: don't wait
        // After a failure, wait before asking TMDB again: a minute with nothing to show (a network blip shouldn't leave
        // the tabs empty), else ten.
        long wait = picks.isEmpty() ? 60_000L : 10 * 60_000L;
        if (!newKey && !newTrakt && failedAt != 0 && sinceFail >= 0 && sinceFail < wait) return;
        int p = period(now);
        boolean stale = newKey || p != period || now - listAt > LIST_EVERY || now < listAt || picks.isEmpty()
                || !listLanguage.equals(Ui.language);
        boolean missing = false;
        for (Pick pick : wanted()) missing |= !pick.detailed || !hasImage(pick) || needsLink(pick);
        for (Pick pick : picks) missing |= "netflix".equals(pick.app) && !pick.netflixChecked;
        boolean checkTrakt = !stale && !newTrakt && Trakt.signedIn(context) && (now - traktCheckedAt > TRAKT_EVERY || now < traktCheckedAt);
        if (!stale && !missing && !checkTrakt && !newTrakt) return;
        keyStamp = stamp;
        traktStamp = trakt;
        fetching = true;
        if (checkTrakt) traktCheckedAt = now;
        io.execute(() -> {
            try {
                boolean list = stale || newTrakt;
                if (checkTrakt) {
                    try {
                        String activity = Trakt.activity(context);
                        if (!activity.isEmpty() && !activity.equals(traktActivity)) {
                            AppLog.w("trakt: the account changed, fetching the picks again");
                            list = true;
                        }
                    } catch (Exception e) {
                        AppLog.w("trakt activity: " + e.getMessage());
                    }
                }
                if (list) {
                    // Only the Trakt account changed: the titles already in the list keep their details.
                    Map<String, Pick> known = new HashMap<>();
                    if (!stale) for (Pick k : picks) if (k.detailed) known.put(key(k), k);
                    fetchList(p, known);
                }
                // One failing title doesn't stop the others; whatever has no app on the TV is not downloaded.
                int failures = 0, tried = 0;
                String last = "";
                for (Pick pick : wanted()) {
                    tried++;
                    try {
                        if (!pick.detailed) fetchDetails(pick);
                        if (pick.pkg != null) download(pick);
                    } catch (Exception e) {
                        failures++;
                        last = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                    findLink(pick);
                }
                // The rows below the first need the details of the rest of the list too (which app streams it).
                for (Pick pick : picks) {
                    if (pick.detailed) continue;
                    try {
                        fetchDetails(pick);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    netflixIds();
                } catch (Exception e) {
                    AppLog.w("netflix ids: " + e.getMessage());
                }
                save();
                if (tried > 0 && failures == tried) throw new IOException(last);
                error = "";
                failedAt = 0;
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                failedAt = System.currentTimeMillis();
                AppLog.w("recommendations: " + error);
            } finally {
                fetching = false;
                writeStatus();
                notifyListeners();
            }
        });
    }

    /**
     * One of your own lists, every `every` ms at most (they change as you watch), and right away when `forWhom` (the
     * Jellyfin user and the card count) changed.
     */
    private void refreshOwn(String kind, String forWhom, long every, Fetch fetch) {
        long now = System.currentTimeMillis(), at = ownAt.containsKey(kind) ? ownAt.get(kind) : 0;
        if (forWhom.equals(ownFor.get(kind)) && now - at < every && now >= at) return;
        if (!ownFetching.add(kind)) return;
        ownAt.put(kind, now);
        ownIo.execute(() -> {
            try {
                List<Pick> list = fetch.run(Prefs.cards());
                ownFor.put(kind, forWhom);
                for (Pick p : list) {
                    try {
                        download(p);
                    } catch (IOException e) {
                        AppLog.w(kind + " image: " + e.getMessage());
                    }
                }
                List<Pick> before = own.get(kind);
                own.put(kind, list);
                for (Pick pick : list) ownPoster(pick);
                cache.edit().putString(kind, Jellyfin.save(list).toString()).apply();
                if (before == null || !sameList(list, before)) notifyListeners();
            } catch (Exception e) {
                AppLog.w(kind + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            } finally {
                ownFetching.remove(kind);
            }
        });
    }

    private static boolean sameList(List<Pick> a, List<Pick> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!key(a.get(i)).equals(key(b.get(i))) || !a.get(i).meta.equals(b.get(i).meta)
                    || !a.get(i).backdrop.equals(b.get(i).backdrop) || a.get(i).progress != b.get(i).progress) return false;
        }
        return true;
    }

    /** Background blur (Prefs.blur()): the ready images are rebuilt with it. */
    void setBlur(int value) {
        synchronized (images) {   // with loadImage's check: nothing built for the old one gets in afterwards
            if (value == blur) return;
            blur = value;
            images.clear();
            posters.clear();
        }
    }

    /** Home screen design: the ready images are rebuilt for it (the light design uses cards, not the whole photo). */
    void setLight(boolean value) {
        if (value == light) return;
        light = value;
        synchronized (images) {
            images.clear();
            posters.clear();
        }
    }

    /**
     * Screensaver: the picks with an app on the TV and an image already on disk, starting with this hour's (the
     * featured one first), never two from the same franchise.
     */
    List<Pick> showcase() {
        List<Pick> out = new ArrayList<>();
        if (!hasKey(context)) return out;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Pick p : wanted()) if (hasImage(p) && seen.add(franchise(p.title))) out.add(p);
        Map<String, Boolean> have = new HashMap<>();
        for (Pick p : picks) {
            if (p.detailed && p.pkg != null && have.computeIfAbsent(p.pkg, this::installed) && hasImage(p)
                    && (p.servicePkg == null || have.computeIfAbsent(p.servicePkg, this::installed))
                    && seen.add(franchise(p.title))) out.add(p);
        }
        return out;
    }

    /** The pick's original image if it's already on disk (the screensaver loads it in its own way), or null. */
    File readyImage(Pick p) {
        return hasImage(p) ? imageFile(p) : null;
    }

    /**
     * While the screensaver is showing: details and image for every pick in the list (not just this hour's), one at a
     * time in the background, so it has more photos. Not used otherwise.
     */
    void prefetchAll() {
        if (!hasKey(context) || fetching) return;
        long sinceFail = System.currentTimeMillis() - failedAt;
        if (failedAt != 0 && sinceFail >= 0 && sinceFail < 10 * 60_000L) return;
        // The list's titles only up to what prune() keeps: more would be downloaded again every minute.
        List<Pick> list = picks;
        List<Pick> todo = new ArrayList<>();
        for (int i = 0; i < list.size() && i < POOL + TRAKT_MAX; i++) {
            Pick p = list.get(i);
            if (!p.detailed || (p.pkg != null && !hasImage(p))) todo.add(p);
        }
        if (todo.isEmpty()) return;
        fetching = true;
        io.execute(() -> {
            int failures = 0;
            String last = "";
            try {
                // One failing title (gone from TMDB, an image that won't download) doesn't stop the others.
                for (Pick p : todo) {
                    try {
                        if (!p.detailed) fetchDetails(p);
                        if (p.pkg != null) download(p);
                    } catch (Exception e) {
                        failures++;
                        last = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                }
                save();
                if (failures == todo.size()) {
                    error = last;
                    failedAt = System.currentTimeMillis();
                    AppLog.w("recommendations (screensaver): " + last);
                }
            } finally {
                fetching = false;
                notifyListeners();
            }
        });
    }

    /** This hour's picks for the TMDB tabs (Explore, Movies, Shows), without repeats. */
    List<Pick> wanted() {
        List<Pick> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String kind : new String[] {null, "movie", "tv"}) {
            for (Pick p : now(kind)) if (seen.add(key(p))) out.add(p);
        }
        return out;
    }

    /** Movies and shows are numbered separately on TMDB: a pick is identified by type + number. */
    static String key(Pick p) {
        if (p.itemId != null) return p.kind + ":" + p.itemId;
        return p.kind + ":" + p.id;
    }

    private void notifyListeners() {
        main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onRecs(); });
    }

    // MARK: - TMDB

    /**
     * TMDB's services in your region, from its movie list and its TV list: the movie list of a region can come back
     * empty while the TV list is full (GB in December 2026, #596). One of the two failing leaves the other.
     */
    private JSONArray providers() throws Exception {
        JSONArray all = new JSONArray();
        Set<Integer> seen = new HashSet<>();
        Exception failed = null;
        int read = 0;
        for (String kind : new String[] {"movie", "tv"}) {
            try {
                JSONArray list = get("/watch/providers/" + kind + "?language=" + lang() + "&watch_region=" + REGION).getJSONArray("results");
                read++;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject o = list.getJSONObject(i);
                    if (seen.add(o.optInt("provider_id"))) all.put(o);
                }
            } catch (Exception e) {
                if (failed == null) failed = e;
            }
        }
        if (read == 0) throw failed;
        return all;
    }

    private void fetchList(int p, Map<String, Pick> known) throws Exception {
        // Whether a service we know is on the TV (and not hidden): with none, and none found by name, the error says so.
        boolean any = false;
        for (String[] s : SERVICES) any |= installed(s[2]);
        // The services the TV has, by their TMDB ids in your region.
        Map<Integer, String[]> services = new HashMap<>();
        JSONArray providers = providers();
        // The TV's other apps by name: a service SERVICES doesn't know is theirs when the names are the same.
        Map<String, String[]> apps = new HashMap<>();
        Set<String> knownPkgs = new HashSet<>();
        for (String[] s : SERVICES) knownPkgs.add(s[2]);
        for (String[] app : HomeApps.launchable(context)) {
            String label = plain(app[1]);
            if (!label.isEmpty() && !NOT_BY_NAME.contains(label) && !knownPkgs.contains(app[0])) apps.put(label, app);
        }
        List<String[]> found = new ArrayList<>();
        for (int i = 0; i < providers.length(); i++) {
            JSONObject o = providers.getJSONObject(i);
            String name = o.optString("provider_name");
            String[] s = service(name, o.optInt("provider_id"));
            if (s == null || !SERVICE_NAME.containsKey(s[1])) {
                String[] app = apps.get(plain(name));
                // A name that only rents or buys waits until it has titles.
                s = app != null && hasTitles(o.optInt("provider_id")) ? new String[] {plain(name), app[0], app[0], app[1]} : null;
                if (s != null) found.add(s);
            }
            // serviceOff too: installed() knows only the last list's names, and one found just now starts off.
            if (s != null && installed(s[2]) && !Prefs.serviceOff(s[1])) services.put(o.getInt("provider_id"), s);
        }
        byName = found;
        writeByName(found);
        if (services.isEmpty()) throw new IOException(any ? NO_APPS : NO_KNOWN_APPS);
        // Signed in to Trakt: what they're in the middle of comes first, then their watchlist and Trakt's
        // recommendations; what they've watched stays out. Trakt failing leaves the picks as they'd be without it.
        // The list keeps the account it was made with (0: none, and always outside :home), so a list the screensaver's
        // process made on Android 11 to 12L is fetched again when :home starts with it.
        long account = Trakt.stamp(context);
        Trakt.Lists trakt = null;
        if (account != 0) {
            try {
                trakt = Trakt.lists(context);
            } catch (Exception e) {
                AppLog.w("trakt: " + e.getMessage());
            }
        }
        final Set<String> watched = trakt == null ? new HashSet<>() : trakt.watched;
        if (trakt != null) {
            traktActivity = trakt.activity;
            traktCheckedAt = System.currentTimeMillis();
        }
        StringBuilder ids = new StringBuilder();
        for (int id : services.keySet()) ids.append(ids.length() == 0 ? "" : "|").append(id);
        String common = "&language=" + lang() + "&watch_region=" + REGION + "&with_watch_monetization_types=" + WATCH_TYPES + "&include_adult=false"
                + "&sort_by=popularity.desc&with_watch_providers=" + URLEncoder.encode(ids.toString(), "UTF-8")
                + (Prefs.hideAnimation() ? "&without_genres=" + ANIMATION : "");
        // 1. Trending this week (TMDB goes by what people are watching and searching for right now), only what is
        //    on one of the TV's services: the details say where (and are then ready).
        List<Pick> hotMovies = new ArrayList<>(), hotShows = new ArrayList<>();
        List<Pick> elseMovies = new ArrayList<>(), elseShows = new ArrayList<>();   // trending, on none of the TV's apps
        for (String kind : new String[] {"movie", "tv"}) {
            JSONArray hot = get("/trending/" + kind + "/week?language=" + lang()).getJSONArray("results");
            List<Pick> candidates = new ArrayList<>();
            for (int i = 0; i < hot.length() && i < 20; i++) add(candidates, hot.getJSONObject(i), kind);
            for (Pick pick : candidates) {
                if (watched.contains(key(pick))) continue;
                try {
                    if (!reuse(pick, known)) fetchDetails(pick);
                } catch (Exception e) {
                    continue;
                }
                pick.section = pick.pkg != null ? TRENDING : EVERYWHERE;
                (pick.pkg != null ? (kind.equals("movie") ? hotMovies : hotShows)
                        : (kind.equals("movie") ? elseMovies : elseShows)).add(pick);
            }
        }
        // 2. Recent releases on the TV's services: movies from the past year and shows with a new episode in the
        //    past 3 months.
        JSONArray movies = get("/discover/movie?vote_count.gte=30&primary_release_date.gte=" + day(-365)
                + "&primary_release_date.lte=" + day(0) + common).getJSONArray("results");
        JSONArray shows = get("/discover/tv?vote_count.gte=20&air_date.gte=" + day(-90) + "&air_date.lte=" + day(0)
                + common).getJSONArray("results");
        List<Pick> newMovies = new ArrayList<>(), newShows = new ArrayList<>();
        for (int i = 0; i < movies.length(); i++) add(newMovies, movies.getJSONObject(i), "movie");
        for (int i = 0; i < shows.length(); i++) add(newShows, shows.getJSONObject(i), "tv");
        newMovies.removeIf(x -> watched.contains(key(x)));
        newShows.removeIf(x -> watched.contains(key(x)));
        // Services with mostly older titles (free ones like Pluto TV) have few or no new ones: their most popular
        // fill the rest, so a tab doesn't show empty cards.
        if (newMovies.size() < MAX_CARDS) {
            JSONArray more = get("/discover/movie?vote_count.gte=30" + common).getJSONArray("results");
            for (int i = 0; i < more.length(); i++) add(newMovies, more.getJSONObject(i), "movie");
        }
        if (newShows.size() < MAX_CARDS) {
            JSONArray more = get("/discover/tv?vote_count.gte=20" + common).getJSONArray("results");
            for (int i = 0; i < more.length(); i++) add(newShows, more.getJSONObject(i), "tv");
        }
        // The "New on your apps" row below the first.
        for (Pick pick : newMovies) pick.section = NEW;
        for (Pick pick : newShows) pick.section = NEW;
        // One title of your Plex library per kind (one of the newest 8, another each time the list is made) among the
        // trending ones: a surprise, not half the row. Its images come now, so a server that sleeps later leaves no gray card.
        if (plexOn()) {
            try {
                long turn = System.currentTimeMillis() / 3600_000L;
                hotMovies = interleave(hotMovies, withImages(oneOf(plexPicks("movie"), (int) turn)));
                hotShows = interleave(hotShows, withImages(oneOf(plexPicks("tv"), (int) turn)));
            } catch (Exception e) {
                AppLog.w("plex: " + e);
            }
        } else if (!Config.PLEX_URL.trim().isEmpty()) {
            AppLog.w("plex: plex_url must be an https://….plex.direct address (and plex_token set): ignored");
        }
        newMovies.removeIf(x -> watched.contains(key(x)));
        newShows.removeIf(x -> watched.contains(key(x)));
        List<Pick> progress = new ArrayList<>(), listMovies = new ArrayList<>(), listShows = new ArrayList<>();
        List<Pick> recMovies = new ArrayList<>(), recShows = new ArrayList<>();
        if (trakt != null) {
            // Up to TRAKT_MAX, about what the tabs show: in progress, up to what a tab shows of each kind; then the
            // watchlist and the recommendations, movies and shows alike. Each title costs a TMDB request, so once
            // there are enough the rest aren't looked up.
            int few = MAX_CARDS * 2 / 5, movieCount = 0, showCount = 0;
            for (Trakt.Progress pr : trakt.progress) {
                boolean movie = pr.key.startsWith("movie:");
                if ((movie ? movieCount : showCount) >= few) continue;
                String tag = pr.season == 0 ? Ui.tr("Continue watching")
                        : pr.paused ? Ui.trf("Continue: S{s} E{e}", "s", pr.season, "e", pr.episode)
                        : Ui.trf("Up next: S{s} E{e}", "s", pr.season, "e", pr.episode);
                if (fromTrakt(pr.key, tag, PROGRESS, progress, known)) {
                    if (movie) movieCount++;
                    else showCount++;
                }
            }
            int each = (TRAKT_MAX - progress.size() + 1) / 2;
            for (String k : trakt.watchlistMovies) if (listMovies.size() < each && !watched.contains(k)) fromTrakt(k, Ui.tr("On your watchlist"), LIKED, listMovies, known);
            for (String k : trakt.watchlistShows) if (listShows.size() < each && !watched.contains(k)) fromTrakt(k, Ui.tr("On your watchlist"), LIKED, listShows, known);
            for (String k : trakt.recommendedMovies) if (listMovies.size() + recMovies.size() < each && !watched.contains(k)) fromTrakt(k, Ui.tr("Recommended on Trakt"), LIKED, recMovies, known);
            for (String k : trakt.recommendedShows) if (listShows.size() + recShows.size() < each && !watched.contains(k)) fromTrakt(k, Ui.tr("Recommended on Trakt"), LIKED, recShows, known);
            // Only titles on one of the TV's apps show; the log says how many that left.
            AppLog.w("trakt: " + trakt.progress.size() + " in progress (" + progress.size() + " on the TV's apps), "
                    + (trakt.watchlistMovies.size() + trakt.watchlistShows.size()) + " on the watchlist (" + (listMovies.size() + listShows.size())
                    + "), " + (trakt.recommendedMovies.size() + trakt.recommendedShows.size()) + " recommended (" + (recMovies.size() + recShows.size()) + ")");
        }
        // Trakt's (in progress, the watchlist, the recommendations), then trending and the new releases; movies and
        // shows alternating, without repeats, up to POOL of TMDB's.
        List<Pick> list = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Pick x : progress) if (seen.add(key(x))) list.add(x);
        alternate(list, seen, listMovies, listShows, TRAKT_MAX);
        alternate(list, seen, recMovies, recShows, TRAKT_MAX);
        int ours = list.size();
        alternate(list, seen, hotMovies, hotShows, ours + POOL);
        alternate(list, seen, newMovies, newShows, ours + POOL);
        if (list.isEmpty()) throw new IOException("TMDB returned no recommendations");
        alternate(list, seen, elseMovies, elseShows, list.size() + 2 * MAX_OWN);
        picks = list;
        traktStamp = account;
        period = p;
        listAt = System.currentTimeMillis();
        listLanguage = Ui.language;
    }

    /**
     * Netflix's own ids for the titles on Netflix, in one question to Wikidata (it links TMDB ids to Netflix's), so OK
     * opens the title in Netflix. Titles it doesn't know (mostly the newest) keep opening Netflix's home.
     */
    private void netflixIds() throws IOException, org.json.JSONException {
        StringBuilder movies = new StringBuilder(), shows = new StringBuilder();
        List<Pick> asked = new ArrayList<>();
        for (Pick p : picks) {
            if (!"netflix".equals(p.app) || p.netflixChecked) continue;
            ("movie".equals(p.kind) ? movies : shows).append(" \"").append(p.id).append('"');
            asked.add(p);
        }
        if (asked.isEmpty()) return;
        String query = "SELECT ?m ?t ?nf WHERE { { VALUES ?m {" + movies + " } ?i wdt:P4947 ?m. } UNION "
                + "{ VALUES ?t {" + shows + " } ?i wdt:P4983 ?t. } ?i wdt:P1874 ?nf. }";
        HttpURLConnection c = (HttpURLConnection) new URL("https://query.wikidata.org/sparql?query="
                + URLEncoder.encode(query, "UTF-8")).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Accept", "application/sparql-results+json");
        c.setRequestProperty("User-Agent", "FreeMyTV/1.0 (https://github.com/ViralOne/free-my-tv)");   // Wikidata asks for one
        JSONArray rows;
        try {
            if (c.getResponseCode() != 200) throw new IOException("Wikidata returned HTTP " + c.getResponseCode());
            rows = new JSONObject(read(c.getInputStream())).getJSONObject("results").getJSONArray("bindings");
        } finally {
            c.disconnect();
        }
        Map<String, String> ids = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            JSONObject m = r.optJSONObject("m"), t = r.optJSONObject("t");
            String key = m != null ? "movie:" + m.optString("value") : t != null ? "tv:" + t.optString("value") : null;
            if (key != null) ids.put(key, r.getJSONObject("nf").optString("value"));
        }
        for (Pick p : asked) {
            p.netflixId = ids.get(key(p));
            p.netflixChecked = true;
        }
    }

    /** A Trakt title ("movie:603") with its details, added to `out` when it's on one of the TV's services. */
    private boolean fromTrakt(String k, String tag, int mine, List<Pick> out, Map<String, Pick> known) {
        Pick p = new Pick();
        p.kind = k.substring(0, k.indexOf(':'));
        p.id = Integer.parseInt(k.substring(k.indexOf(':') + 1));
        p.title = "";
        p.tag = tag;
        p.mine = mine;
        try {
            if (!reuse(p, known)) fetchDetails(p);
        } catch (Exception e) {
            return false;
        }
        if (p.pkg == null || p.backdrop == null) return false;
        out.add(p);
        return true;
    }

    /** The details of the same title in the list before (`known`), with this one's tag; false: not there. */
    private static boolean reuse(Pick p, Map<String, Pick> known) {
        Pick k = known.get(key(p));
        if (k == null) return false;
        p.title = k.title;
        p.backdrop = k.backdrop;
        p.poster = k.poster;
        p.app = k.app;
        p.pkg = k.pkg;
        p.servicePkg = k.servicePkg;
        p.link = k.link;
        String meta = k.meta == null ? "" : k.meta;
        if (k.tag != null && meta.startsWith(k.tag)) meta = meta.substring(k.tag.length()).replaceFirst("^ · ", "");
        p.meta = p.tag == null ? meta : meta.isEmpty() ? p.tag : p.tag + " · " + meta;
        p.detailed = true;
        return true;
    }

    /** Language of titles and genres (TMDB's "fr-FR", "zh-CN"…); the services come from the region. */
    private static String lang() {
        String lang = Ui.language;
        if (lang.equals("en")) return "en-US";
        if (lang.equals("pt")) return "pt-BR";
        if (lang.equals("es")) return "ES".equals(java.util.Locale.getDefault().getCountry()) ? "es-ES" : "es-MX";
        if (lang.equals("de")) return "de-DE";   // TMDB's de-AT and de-CH have few translations of their own
        if (lang.indexOf('-') > 0) return lang;
        return lang + "-" + Ui.locale().getCountry();
    }

    /** A list of just one of `list`, the one this hour's period points at (empty for an empty list). */
    private static List<Pick> oneOf(List<Pick> list, int period) {
        List<Pick> out = new ArrayList<>();
        if (!list.isEmpty()) out.add(list.get(Math.floorMod(period, list.size())));
        return out;
    }

    /** The picks whose backdrop could be downloaded (the poster is a bonus: without it the card crops the backdrop). */
    private List<Pick> withImages(List<Pick> list) {
        List<Pick> out = new ArrayList<>();
        for (Pick pick : list) {
            try {
                download(pick);
                out.add(pick);
            } catch (IOException e) {
                AppLog.w("plex image: " + e.getMessage());
            }
        }
        return out;
    }

    private static List<Pick> interleave(List<Pick> a, List<Pick> b) {
        List<Pick> out = new ArrayList<>();
        for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
            if (i < a.size()) out.add(a.get(i));
            if (i < b.size()) out.add(b.get(i));
        }
        return out;
    }

    private static void alternate(List<Pick> out, java.util.Set<String> seen, List<Pick> a, List<Pick> b, int max) {
        for (int i = 0; i < Math.max(a.size(), b.size()) && out.size() < max; i++) {
            if (i < a.size() && seen.add(key(a.get(i)))) out.add(a.get(i));
            if (i < b.size() && out.size() < max && seen.add(key(b.get(i)))) out.add(b.get(i));
        }
    }

    /** The date `offset` days from today, as "2026-10-19" (negative = in the past). */
    private static String day(int offset) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, offset);
        return String.format(Locale.US, "%04d-%02d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
    }

    private static void add(List<Pick> list, JSONObject o, String kind) {
        String backdrop = o.optString("backdrop_path", "");
        if (backdrop.isEmpty() || "null".equals(backdrop)) return;
        if (Prefs.hideAnimation() && animated(o)) return;
        Pick p = new Pick();
        p.id = o.optInt("id");
        p.kind = kind;
        p.title = o.optString(kind.equals("movie") ? "title" : "name");
        p.backdrop = backdrop;
        String poster = o.optString("poster_path", "");
        p.poster = poster.isEmpty() || "null".equals(poster) ? null : poster;
        list.add(p);
    }

    private static boolean animated(JSONObject o) {
        JSONArray genres = o.optJSONArray("genre_ids");
        for (int i = 0; genres != null && i < genres.length(); i++) if (genres.optInt(i) == ANIMATION) return true;
        return false;
    }

    private static String runtime(int minutes) {
        if (minutes <= 0) return null;
        return minutes >= 60 ? Ui.trf("{h}h {m}m", "h", minutes / 60, "m", minutes % 60) : Ui.trf("{m}m", "m", minutes);
    }

    private static String seasons(int n) {
        return n <= 0 ? null : Ui.plural("plural|one:{n} season|other:{n} seasons", n);
    }

    /** Genre, runtime (or seasons) and the service it's on, among the ones the TV has. */
    private void fetchDetails(Pick p) throws Exception {
        JSONObject o = get("/" + p.kind + "/" + p.id
                + "?language=" + lang() + "&append_to_response=watch/providers,images" + (Config.OPEN_IN_STREMIO ? ",external_ids" : "") + "&include_image_language=null," + Ui.language.replaceAll("-.*", "") + ",en");
        p.title = title(p, o);
        String poster = o.optString("poster_path", "");
        if (!poster.isEmpty() && !"null".equals(poster)) p.poster = poster;
        String best = bestBackdrop(o.optJSONObject("images"));
        if (best != null) p.backdrop = best;
        else if (p.backdrop == null && !o.isNull("backdrop_path")) p.backdrop = o.optString("backdrop_path");   // a watchlist title
        p.logo = bestLogo(o.optJSONObject("images"));
        List<String> parts = new ArrayList<>();
        JSONArray genres = o.optJSONArray("genres");
        if (p.kind.equals("tv")) parts.add(Ui.tr("Series"));
        if (genres != null && genres.length() > 0) {
            String name = genres.getJSONObject(0).optString("name");
            parts.add(genre(name));
        }
        String length = p.kind.equals("movie") ? runtime(o.optInt("runtime")) : seasons(o.optInt("number_of_seasons"));
        if (length != null) parts.add(length);
        JSONObject wp = o.optJSONObject("watch/providers");
        JSONObject br = wp == null ? null : wp.optJSONObject("results") == null ? null : wp.optJSONObject("results").optJSONObject(REGION);
        // A subscription first, then a free service with ads (Pluto TV, Tubi), then a free one: never rent or buy.
        for (String type : new String[] {"flatrate", "ads", "free"}) {
            JSONArray list = br == null ? null : br.optJSONArray(type);
            for (int i = 0; list != null && i < list.length() && p.app == null; i++) {
                String[] s = service(list.getJSONObject(i).optString("provider_name"), list.getJSONObject(i).optInt("provider_id"));
                if (s != null && installed(s[2])) {
                    p.app = s[1];
                    p.pkg = s[2];
                }
            }
        }
        if (p.app != null) parts.add(name(p.app));
        if (p.tag != null) parts.add(0, p.tag);
        JSONObject ext = o.optJSONObject("external_ids");
        String imdb = ext == null ? "" : ext.optString("imdb_id", "");
        String nuvio = p.app == null ? null : nuvio();
        if (nuvio != null) {     // the meta still names the TV's app it's on
            p.servicePkg = p.pkg;   // its switch in Picks from (and the app itself) still decide whether it shows
            p.app = "nuvio";
            p.pkg = nuvio;
            p.link = nuvioLink(p.kind, p.id);
        } else if (p.app != null && lampa()) {   // Lampa reads the TMDB id itself, so no external_ids lookup
            p.servicePkg = p.pkg;
            p.app = "lampa";
            p.pkg = LAMPA;
            p.link = lampaLink(p.kind, p.id);
        } else if (p.app != null && stremio() && imdb.startsWith("tt")) {
            p.servicePkg = p.pkg;
            p.app = "stremio";
            p.pkg = STREMIO;
            p.link = "stremio:///detail/" + (p.kind.equals("movie") ? "movie" : "series") + "/" + imdb;
        }
        p.meta = String.join(" · ", parts);
        p.detailed = true;
    }

    /**
     * Without a title in the TV's language TMDB answers with the original one, so a Korean series on a German TV reads
     * "닥터X: 하얀 마피아의 시대". Then the English title, when TMDB has one (one more request, only for those).
     */
    private String title(Pick p, JSONObject o) {
        String field = p.kind.equals("movie") ? "title" : "name";
        String own = o.optString(field, p.title);
        String original = o.optString("original_language");
        String lang = Ui.language.replaceAll("-.*", "");   // TMDB's original_language has no country: "zh", not "zh-CN"
        if (lang.equals("en") || own.isEmpty() || !own.equals(o.optString("original_" + field))
                || lang.equals(original) || "en".equals(original)) return own;
        try {
            String english = get("/" + p.kind + "/" + p.id + "?language=en-US").optString(field);
            return english.isEmpty() ? own : english;
        } catch (Exception e) {
            return own;
        }
    }

    /** TV genres that TMDB returns in English even in other languages (pt-BR, es, de…). */
    private static String genre(String name) {
        switch (name) {
            case "Action & Adventure": return Ui.tr("genre|Action & Adventure");
            case "Sci-Fi & Fantasy": return Ui.tr("genre|Sci-Fi & Fantasy");
            case "War & Politics": return Ui.tr("genre|War & Politics");
            case "Kids": return Ui.tr("genre|Kids");
            case "News": return Ui.tr("genre|News");
            case "Soap": return Ui.tr("genre|Soap");
            case "Talk": return Ui.tr("genre|Talk");
            default: return name;
        }
    }

    /**
     * The title's best backdrop: no text written over it (our own text goes on top of it), the closest to 1920 wide
     * (larger only costs download, disk and decoding) and, on a tie, the highest rated.
     */
    private static String bestBackdrop(JSONObject images) {
        JSONArray list = images == null ? null : images.optJSONArray("backdrops");
        String best = null;
        double bestScore = -1;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject b = list.optJSONObject(i);
            if (b == null || b.optString("file_path", "").isEmpty()) continue;
            boolean textless = b.isNull("iso_639_1");
            int width = b.optInt("width");
            double score = (textless ? 1e7 : 0) + Math.min(width, 1920) * 100 - Math.max(0, width - 1920) + b.optDouble("vote_average", 0);
            if (score > bestScore) {
                bestScore = score;
                best = b.optString("file_path");
            }
        }
        return best;
    }

    /** The title's logo in the TV's language, else English, else any: the most voted, as a PNG (SVGs can't be drawn). */
    private static String bestLogo(JSONObject images) {
        JSONArray list = images == null ? null : images.optJSONArray("logos");
        String best = null;
        double bestScore = -1;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject l = list.optJSONObject(i);
            String path = l == null ? "" : l.optString("file_path", "");
            if (!path.endsWith(".png")) continue;
            String lang = l.optString("iso_639_1", "");
            double score = (lang.equals(Ui.language.replaceAll("-.*", "")) ? 2e6 : lang.equals("en") ? 1e6 : 0) + l.optDouble("vote_average", 0) * 1000
                    + Math.min(l.optInt("width"), 1000);
            if (score > bestScore) {
                bestScore = score;
                best = path;
            }
        }
        return best;
    }

    /** The SERVICES row for a TMDB name: the installed one first, when a service has more than one package. */
    private String[] service(String name, int providerId) {
        String n = name.toLowerCase(Locale.ROOT);
        String[] first = null;
        // "HBO Max Amazon Channel", "Apple TV Amazon Channel"...: a subscription sold inside another app, not this one.
        if (n.contains(" channel")) return null;
        for (String[] s : SERVICES) {
            // Apple TV: only the streaming service (TMDB provider 350); provider 2 is the Apple TV Store (rent or buy).
            if (s[1].equals("appletv") && providerId != 350) continue;
            if (!(s[0].equals("max") ? n.matches(".*\\bmax\\b.*") : WHOLE_NAME.contains(s[0]) ? n.equals(s[0]) : n.contains(s[0]))) continue;
            if (installed(s[2])) return s;
            if (first == null) first = s;
        }
        if (first == null) for (String[] s : byName) if (s[0].equals(plain(name))) return s;
        return first;
    }

    /** The streaming services whose app is on this TV, as {key, name}, for Home Settings (Picks from). */
    static List<String[]> installedServices(Context c) {
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String[] s : SERVICES) {
            if (HomeApps.launchIntent(c.getPackageManager(), s[2]) != null && seen.add(s[1])) out.add(new String[] {s[1], SERVICE_NAME.get(s[1])});
        }
        for (String[] s : readByName(c)) {
            if (HomeApps.launchIntent(c.getPackageManager(), s[2]) != null && seen.add(s[1])) out.add(new String[] {s[1], s[3]});
        }
        return out;
    }

    private final Map<String, long[]> installedAt = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The service's app is on the TV, and the person hasn't switched the service off (Home Settings > Picks from; the
     * hide_services line of config.properties is where those switches start: an app the TV ships without a subscription).
     */
    private boolean installed(String pkg) {
        for (String[] s : SERVICES) if (s[2].equals(pkg) && Prefs.serviceOff(s[1])) return false;
        for (String[] s : byName) if (s[2].equals(pkg) && Prefs.serviceOff(s[1])) return false;
        // Asked of Android at most every 30 s per app (the rows ask often).
        long now = SystemClock.uptimeMillis();
        long[] seen = installedAt.get(pkg);
        if (seen != null && now - seen[1] < 30_000) return seen[0] == 1;
        boolean yes = HomeApps.launchIntent(context.getPackageManager(), pkg) != null;
        installedAt.put(pkg, new long[] {yes ? 1 : 0, now});
        return yes;
    }

    private boolean stremio() {
        return Config.OPEN_IN_STREMIO && HomeApps.launchIntent(context.getPackageManager(), STREMIO) != null;
    }

    /** open_in_lampa is on and Lampa is on the TV. A build of it that doesn't take the address opens on its own home
     *  (HomeApps.open's fallback). */
    private boolean lampa() {
        return Config.OPEN_IN_LAMPA && HomeApps.launchIntent(context.getPackageManager(), LAMPA) != null;
    }

    /** Nuvio's package when open_in_nuvio is on and the app is on the TV: the release APK first, else Google Play's. */
    private String nuvio() {
        if (!Config.OPEN_IN_NUVIO) return null;
        for (String pkg : NUVIO) if (HomeApps.launchIntent(context.getPackageManager(), pkg) != null) return pkg;
        return null;
    }

    /** Nuvio's own page for a title (nuvio://tmdb/movie/603), as the web app sends it to the TV on LG and Samsung. */
    static String nuvioLink(String kind, long id) {
        return "nuvio://tmdb/" + ("movie".equals(kind) ? "movie" : "series") + "/" + id;
    }

    /** The title's address on themoviedb.org (https://www.themoviedb.org/movie/603), which Lampa opens as its card. */
    static String lampaLink(String kind, long id) {
        return "https://www.themoviedb.org/" + ("movie".equals(kind) ? "movie" : "tv") + "/" + id;
    }

    private long sourceStamp() {
        long stamp = ((key().hashCode() * 31L + REGION.hashCode()) * 31L + (Prefs.hideAnimation() ? 1 : 0)) * 31L + Config.PLEX_URL.hashCode();
        if (stremio()) stamp = stamp * 31L + 1;   // off: the same stamp as before, so nothing is fetched again
        if (lampa()) stamp = stamp * 31L + 2;
        String nuvio = nuvio();
        if (nuvio != null) stamp = stamp * 31L + nuvio.hashCode();
        for (String[] service : SERVICES) stamp = stamp * 31L + (installed(service[2]) ? service[2].hashCode() : 0);
        // Switched on, one found by name counts; off, finding it changes nothing, so nothing is fetched again (a 0 would:
        // it still multiplies the stamp by 31).
        for (String[] service : byName) if (installed(service[2])) stamp = stamp * 31L + service[2].hashCode();
        return stamp;
    }

    // MARK: - Watchmode (the title's own page in its app; the free plan's web addresses are what the apps open)

    private static String linkKey(Pick p) {
        return "wm2:" + p.kind + p.id + p.app;   // wm2: links found before the channel check are looked up again
    }

    private boolean needsLink(Pick p) {
        return linksOn() && p.id > 0 && p.pkg != null && p.link == null
                && cache.getString(linkKey(p), null) == null && System.currentTimeMillis() >= linkRetryAt;
    }

    /**
     * A key is set, Watchmode hasn't refused it (a refused key isn't tried again until it changes) and the picks are on
     * the home screen: with Continue Watching or the clock there, nothing opens them, so no lookups spend the quota.
     */
    private boolean linksOn() {
        String key = watchmodeKey();
        return !key.isEmpty() && cache.getInt("wm:refused", 0) != key.hashCode() && Prefs.topContent().equals(Prefs.TOP_PICKS);
    }

    /** Sets p.link from what was looked up before, or looks it up (2 requests of the free plan's 2,500 a month). */
    private void findLink(Pick p) {
        if (!linksOn() || p.id < 0 || p.pkg == null || p.link != null) return;
        String saved = cache.getString(linkKey(p), null);
        if (saved != null) {
            p.link = saved.isEmpty() ? null : saved;
            return;
        }
        if (System.currentTimeMillis() < linkRetryAt) return;
        try {
            String link = "";
            JSONArray found = new JSONObject(watchmode("/search/?search_field=tmdb_" + p.kind + "_id&search_value=" + p.id, watchmodeKey()))
                    .optJSONArray("title_results");
            if (found != null && found.length() > 0) {
                JSONArray sources = new JSONArray(watchmode("/title/" + found.getJSONObject(0).getInt("id") + "/sources/?regions=" + REGION, watchmodeKey()));
                String[] service = null;
                for (String[] s : SERVICES) if (s[1].equals(p.app)) service = s;
                for (String[] s : byName) if (s[1].equals(p.app)) service = s;
                for (int i = 0; service != null && i < sources.length() && link.isEmpty(); i++) {
                    JSONObject s = sources.getJSONObject(i);
                    String words = s.optString("name").toLowerCase(Locale.ROOT), name = words.replace(" ", "");
                    String want = service[0].replace(" ", "");
                    // Not a channel sold inside another app ("AppleTV+ Amazon Channel", "Paramount+ (Via Amazon Prime)"):
                    // that link opens Amazon or Apple's app, not the one the pick is for.
                    boolean resold = name.contains("channel") || name.contains("(via");
                    // Max as a word, as for TMDB's providers: Watchmode calls it "HBO Max" again, and Cinemax isn't it.
                    boolean same = !resold && (want.equals("max") ? words.matches(".*\\bmax\\b.*")
                            : WHOLE_NAME.contains(want) ? name.equals(want) : name.contains(want));
                    if (same && s.optString("type").equals("sub") && s.optString("web_url").startsWith("https://")) link = s.optString("web_url");
                }
            }
            cache.edit().putString(linkKey(p), link).apply();
            p.link = link.isEmpty() ? null : link;
        } catch (Exception e) {
            if ("Watchmode returned HTTP 401".equals(e.getMessage())) {
                cache.edit().putInt("wm:refused", watchmodeKey().hashCode()).apply();
            }
            linkRetryAt = System.currentTimeMillis() + 10 * 60_000L;   // quota or network: not again right away
            AppLog.w("watchmode: " + e.getMessage());
        }
    }

    private static String watchmode(String path, String key) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.watchmode.com/v1" + path + (path.contains("?") ? "&" : "?")
                + "apiKey=" + URLEncoder.encode(key, "UTF-8")).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Watchmode returned HTTP " + code);
            return read(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private JSONObject get(String path) throws IOException, org.json.JSONException {
        String key = key();
        if (key.isEmpty()) throw new IOException("no TMDB key");
        return request(path, key);
    }

    private static final String REJECTED = "TMDB rejected the key";

    private static JSONObject request(String path, String key) throws IOException, org.json.JSONException {
        boolean bearer = key.startsWith("eyJ");   // read access token (v4) or API key (v3)
        String url = API + path + (bearer ? "" : (path.contains("?") ? "&" : "?") + "api_key=" + URLEncoder.encode(key, "UTF-8"));
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Accept", "application/json");
        if (bearer) c.setRequestProperty("Authorization", "Bearer " + key);
        try {
            int code = c.getResponseCode();
            if (code == 401) throw new IOException(REJECTED);
            if (code != 200) throw new IOException("TMDB returned HTTP " + code);
            return new JSONObject(read(c.getInputStream()));
        } finally {
            c.disconnect();
        }
    }

    // MARK: - Plex (your own library: config.properties "plex_url" and "plex_token")

    /** Only Plex's own https://….plex.direct address (it has a valid certificate): a typo never gets the account token. */
    private static boolean plexOn() {
        String url = Config.PLEX_URL.trim();
        if (Config.PLEX_TOKEN.trim().isEmpty() || !url.startsWith("https://")) return false;
        try {
            String host = new java.net.URI(url).getHost();
            return host != null && host.endsWith(".plex.direct");
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    /** The connection to the server, with the usual certificate checks: plex_url is Plex's own https://...plex.direct address. */
    private static HttpURLConnection plexOpen(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(Config.PLEX_URL.trim().replaceAll("/+$", "") + path).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(false);   // HttpURLConnection keeps custom headers across hosts: the token must not follow a redirect
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("X-Plex-Token", Config.PLEX_TOKEN.trim());
        return c;
    }

    private static JSONObject plexGet(String path) throws Exception {
        HttpURLConnection c = plexOpen(path);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Plex returned HTTP " + code);
            return new JSONObject(read(c.getInputStream())).getJSONObject("MediaContainer");
        } finally {
            c.disconnect();
        }
    }

    /** The newest movies ("movie") or shows ("tv") in the Plex libraries, up to 8. Negative id: apart from TMDB's. */
    private List<Pick> plexPicks(String kind) throws Exception {
        List<Pick> out = new ArrayList<>();
        String server = plexGet("/identity").getString("machineIdentifier");
        JSONArray sections = plexGet("/library/sections").getJSONArray("Directory");
        for (int i = 0; i < sections.length(); i++) {
            JSONObject sec = sections.getJSONObject(i);
            if (!sec.optString("type").equals(kind.equals("movie") ? "movie" : "show")) continue;
            JSONArray items = plexGet("/library/sections/" + sec.getString("key")
                    + "/all?sort=addedAt:desc&X-Plex-Container-Start=0&X-Plex-Container-Size=8").optJSONArray("Metadata");
            for (int j = 0; items != null && j < items.length(); j++) {
                JSONObject m = items.getJSONObject(j);
                if (m.optString("art").isEmpty()) continue;
                Pick p = new Pick();
                p.id = -m.getInt("ratingKey");
                p.kind = kind;
                p.title = m.optString("title");
                p.backdrop = m.getString("art");     // the path carries a version: a new image is a new file
                p.poster = m.optString("thumb");
                // Plex's own route to the title page (a movie's info, a show's seasons); the slug only decorates it.
                p.link = "plex://libraries/" + server + "/" + (kind.equals("movie") ? "movie" : "show") + "/"
                        + p.title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-") + "/" + m.getInt("ratingKey");
                p.app = "plex";
                p.pkg = "com.plexapp.android";
                List<String> parts = new ArrayList<>();
                if (kind.equals("tv")) parts.add(Ui.tr("Series"));
                JSONArray genres = m.optJSONArray("Genre");
                if (genres != null && genres.length() > 0) {
                    String name = genres.getJSONObject(0).optString("tag");
                    parts.add(genre(name));
                }
                String length = kind.equals("movie") ? runtime(m.optInt("duration") / 60000) : seasons(m.optInt("childCount"));
                if (length != null) parts.add(length);
                parts.add("Plex");
                p.meta = String.join(" · ", parts);
                p.detailed = true;
                out.add(p);
            }
        }
        return out.size() > 8 ? out.subList(0, 8) : out;
    }

    // MARK: - Images (originals on disk, enough for the whole list; this hour's kept ready in memory)

    private void download(Pick p) throws IOException {
        File f = imageFile(p);
        // Your own servers' pictures: a Jellyfin path, or a full https address (Hikari's AniList covers).
        if (p.image != null) {
            if (!f.exists()) fetchFile(f, p.image.startsWith("https://") ? (HttpURLConnection) new URL(p.image).openConnection() : Jellyfin.open(p.image));
            File own = ownPosterFile(p);
            if (own != null && !own.exists()) {
                try {
                    fetchFile(own, Jellyfin.open(p.posterImage));
                } catch (IOException e) {
                    AppLog.w("poster: " + e.getMessage());
                }
            }
            return;
        }
        if (!f.exists()) fetchFile(f, p.id < 0
                ? plexOpen("/photo/:/transcode?width=1920&height=1080&minSize=1&url=" + URLEncoder.encode(p.backdrop, "UTF-8"))
                : (HttpURLConnection) new URL(IMAGES + p.backdrop).openConnection());
        File poster = posterFile(p);
        if (poster == null || poster.exists()) return;
        try {   // the narrow cards: without a poster they crop the backdrop
            fetchFile(poster, p.id < 0
                    ? plexOpen("/photo/:/transcode?width=500&height=750&minSize=1&url=" + URLEncoder.encode(p.poster, "UTF-8"))
                    : (HttpURLConnection) new URL(POSTERS + p.poster).openConnection());
        } catch (IOException e) {
            AppLog.w("poster: " + e.getMessage());
        }
    }

    /**
     * A card built before its Jellyfin poster came (from the saved list at start) gets it now, on the pictures' queue:
     * the narrow card then shows the poster, not the wide picture cut down.
     */
    private void ownPoster(Pick p) {
        File f = ownPosterFile(p);
        if (f == null || !f.exists() || p.backdrop == null) return;
        synchronized (images) {
            if (!images.containsKey(p.backdrop) || posters.containsKey(p.backdrop)) return;
        }
        imageIo.execute(() -> {
            Poster poster = loadPoster(p);
            if (poster == null) return;
            synchronized (images) {
                if (!images.containsKey(p.backdrop)) return;
                posters.put(p.backdrop, poster);
            }
            notifyListeners();
        });
    }

    /** Jellyfin's poster for one of your own titles, or null (none, or not one of yours). */
    private File ownPosterFile(Pick p) {
        return p.posterImage == null ? null : new File(new File(context.getCacheDir(), "recs"), "jp" + p.posterImage.replaceAll("[^A-Za-z0-9]", ""));
    }

    private File posterFile(Pick p) {
        return p.poster == null || p.poster.isEmpty() ? null : new File(new File(context.getCacheDir(), "recs"), "p" + p.poster.replace("/", ""));
    }

    private void fetchFile(File f, HttpURLConnection c) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        // Its own .part per thread: the list task and the pictures' queue may download the same image at once.
        File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw e;
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(f)) throw new IOException("couldn't save the image");
        prune(f.getParentFile(), 24 + 4 * Prefs.cards());
    }

    /**
     * Reads the photo (≥ the UI's width) and builds the backdrop (Backdrop: cards plus frosted and glass versions).
     * False when the design or the blur changed while it was built: that one is thrown away.
     */
    private boolean loadImage(Pick p) {
        synchronized (images) {
            if (images.containsKey(p.backdrop)) return true;
        }
        File f = imageFile(p);
        try {
            download(p);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), bounds);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            int need = light ? Backdrop.WIDE_W : Backdrop.W;   // the light design builds its cards from the wide card's width
            while (bounds.outWidth / (opts.inSampleSize * 2) >= need) opts.inSampleSize *= 2;
            Bitmap b = BitmapFactory.decodeFile(f.getPath(), opts);
            if (b == null) throw new IOException("unreadable image");
            AppLog.w("backdrop \u201c" + p.title + "\u201d: " + bounds.outWidth + "×" + bounds.outHeight + " → " + need + " wide");
            boolean forLight = light;
            int level = blur;
            Backdrop backdrop = Backdrop.make(b, forLight, level);
            if (forLight != light || level != blur) return false;   // the design or the blur changed midway: this one is stale
            Poster poster = forLight ? loadPoster(p) : null;
            synchronized (images) {
                if (forLight != light || level != blur) return false;
                images.put(p.backdrop, backdrop);
                // Only the cards on screen and the next few (each ~1.3 MB of blurred copies on the Java heap besides
                // ~2.6 MB of GPU images: the TV has little memory to spare). Other tabs load when you go to them.
                int max = forLight ? CARDS_READY + 2 : 4;
                while (images.size() > max) images.remove(images.keySet().iterator().next());
                if (poster != null) posters.put(p.backdrop, poster);
                posters.keySet().retainAll(images.keySet());
            }
            notifyListeners();
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            AppLog.w("recommendation image: " + e.getMessage());
        }
        return true;
    }

    /**
     * Home is hidden and the TV is short of memory: the rows' posters, the widened cards' pictures and the logos go
     * (they come back from the disk cache in a moment). Dropped, not recycled: a frame being drawn may still use one.
     */
    void trimPictures() {
        synchronized (rowPosters) {
            rowPosters.clear();
            blurs.clear();
        }
        synchronized (stills) { stills.clear(); }
        synchronized (logos) { logos.clear(); }
    }

    /** The poster at the narrow card's size, or null (not downloaded yet or unreadable). */
    private Poster loadPoster(Pick p) {
        File f = posterFile(p);
        // Your own servers' titles have no TMDB poster: an upright cover (Hikari's AniList covers) is one already.
        File jellyfin = ownPosterFile(p);
        if ((f == null || !f.exists()) && jellyfin != null && jellyfin.exists()) f = jellyfin;
        boolean own = (f == null || !f.exists()) && p.image != null;
        if (own) f = imageFile(p);
        if (f == null || !f.exists()) return null;
        if (own) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), bounds);
            if (bounds.outHeight <= bounds.outWidth) return null;   // a landscape picture: the wide one cut down does
        }
        Bitmap full = BitmapFactory.decodeFile(f.getPath());
        if (full == null) {
            //noinspection ResultOfMethodCallIgnored
            if (!own) f.delete();
            return null;
        }
        // A poster is 2:3 and the narrow card a little wider: the strip comes off the bottom (the credits' end), not
        // half off the top, where the title often is.
        Bitmap card = Backdrop.card(full, Backdrop.TALL_W, Backdrop.TALL_H, 0);
        if (card != full && !full.isRecycled()) full.recycle();   // the decoded 500 × 750 poster is 1.5 MB
        return new Poster(card);
    }

    Poster poster(Pick p) {
        synchronized (images) {
            return p == null || p.backdrop == null ? null : posters.get(p.backdrop);
        }
    }

    void trim() {
        // Explore's picks stay: the home screen opens on that tab, so its cards are never gray when you come back.
        java.util.Set<String> keep = new java.util.HashSet<>();
        for (Pick p : now(null)) if (p.backdrop != null) keep.add(p.backdrop);
        synchronized (images) {
            images.keySet().retainAll(keep);
            posters.keySet().retainAll(keep);
        }
    }

    /** Keeps the `keep` newest images (every tab's cards fit, so they aren't downloaded again and again). */
    private static void prune(File dir, int keep) {
        // A download cut off when the system stopped the app leaves its .part behind.
        long stale = System.currentTimeMillis() - 10 * 60_000L;
        File[] parts = dir.listFiles((d, name) -> name.endsWith(".part"));
        for (int i = 0; parts != null && i < parts.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            if (parts[i].lastModified() < stale) parts[i].delete();
        }
        File[] files = dir.listFiles((d, name) -> !name.endsWith(".part"));
        if (files == null || files.length <= keep) return;
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < files.length - keep; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }

    // MARK: - List cache

    private void save() {
        try {
            JSONArray a = new JSONArray();
            for (Pick p : picks) {
                a.put(new JSONObject().put("id", p.id).put("kind", p.kind).put("title", p.title).put("backdrop", p.backdrop)
                        .put("poster", p.poster == null ? "" : p.poster).put("link", p.link == null ? "" : p.link)
                        .put("meta", p.meta).put("app", p.app == null ? "" : p.app).put("pkg", p.pkg == null ? "" : p.pkg)
                        .put("detailed", p.detailed).put("section", p.section == null ? "" : p.section)
                        .put("netflixId", p.netflixId == null ? "" : p.netflixId).put("netflixChecked", p.netflixChecked)
                        .put("logo", p.logo == null ? "" : p.logo)

                        .put("servicePkg", p.servicePkg == null ? "" : p.servicePkg)
                        .put("tag", p.tag == null ? "" : p.tag).put("mine", p.mine).put("detailed", p.detailed));
            }
            SharedPreferences.Editor e = cache.edit().putString("picks", a.toString()).putInt("period", period).putLong("listAt", listAt)
                    .putString("traktActivity", traktActivity).putLong("traktStamp", traktStamp)
                    .putString("language", listLanguage)
                    .putLong("keyStamp", keyStamp).putInt("version", CACHE_VERSION);
            // Watchmode links of titles no longer in the list go (the refused-key mark stays).
            Set<String> keep = new HashSet<>();
            for (Pick p : picks) keep.add(linkKey(p));
            for (String k : cache.getAll().keySet()) if ((k.startsWith("wm:") || k.startsWith("wm2:")) && !k.equals("wm:refused") && !keep.contains(k)) e.remove(k);
            e.apply();
        } catch (Exception ignored) {
        }
    }

    private static List<Pick> parse(JSONArray a) {
        List<Pick> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Pick p = new Pick();
            p.id = o.optInt("id");
            p.kind = o.optString("kind");
            p.title = o.optString("title");
            p.backdrop = o.optString("backdrop");
            p.poster = o.optString("poster");
            p.link = o.optString("link").isEmpty() ? null : o.optString("link");
            p.meta = o.optString("meta");
            p.app = o.optString("app").isEmpty() ? null : o.optString("app");
            p.pkg = o.optString("pkg").isEmpty() ? null : o.optString("pkg");
            p.servicePkg = o.optString("servicePkg").isEmpty() ? null : o.optString("servicePkg");
            p.tag = o.optString("tag").isEmpty() ? null : o.optString("tag");
            p.mine = o.optInt("mine");
            p.detailed = o.optBoolean("detailed");
            p.section = o.optString("section").isEmpty() ? null : o.optString("section");
            p.poster = o.optString("poster").isEmpty() ? null : o.optString("poster");
            p.netflixId = o.optString("netflixId").isEmpty() ? null : o.optString("netflixId");
            p.netflixChecked = o.optBoolean("netflixChecked");
            p.logo = o.optString("logo").isEmpty() ? null : o.optString("logo");
            out.add(p);
        }
        return out;
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        return out.toString(StandardCharsets.UTF_8.name());
    }
}
