package local.muse.extension.twitter.patches.links;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Strip affiliate links" — cleans the URL of every link entity in a post
 * before the user ever taps it.
 *
 * Hooked from the patch side into
 * Lcom/twitter/model/json/core/JsonUrlEntity$$JsonObjectMapper;->parse,
 * right before the parsed entity is returned. At that point the entity
 * still carries the raw API fields (verified against X 12.19.1):
 *
 *   b = url_https (t.co), c = expanded_url, d = display_url, e = url (t.co)
 *
 * The expanded URL is cleaned and written back into c, and also into
 * b/e — the fields the app actually opens — so a tap goes straight to
 * the cleaned destination instead of through t.co with the affiliate
 * parts still attached (the same trick Piko's "No shortened URL" uses,
 * entity.e = entity.c).
 *
 * Cleaning rules are a port of the user's アフィリンク外し Space
 * (server/src/actions.ts), so both tools agree:
 *  - Amazon with an ASIN: normalised to https://<host>/dp/<ASIN>,
 *    every query param dropped.
 *  - Amazon without an ASIN: tag/th/psc and the pd_rd_/pf_rd_ families
 *    plus generic affiliate/tracking params dropped, path kept.
 *  - Other shops: only known affiliate/tracking params dropped
 *    (aff*, utm_*, click ids, ...); scid is dropped only when its value
 *    marks it as an affiliate id; product-identifying params
 *    (id, item_id, sku, color, ...) are never dropped.
 *  - x.com / twitter.com links are left completely alone.
 *
 * Short links whose affiliate payload lives behind a redirect
 * (amzn.to, a.r10.to, hb.afl.rakuten.co.jp, bit.ly, ...) are resolved
 * first: redirects are followed manually (no cookies are stored, the
 * merchant page itself is never fetched — following stops at the
 * first non-redirect response), the final URL is then cleaned.
 * Results, including failures, are cached for the process lifetime
 * so timeline re-parses never repeat the network work. Resolution
 * runs on the API deserialisation thread (JSON parsing is off the UI
 * thread); a dead short link costs at most the connect/read timeout.
 *
 * Everything fails open: any error leaves the entity untouched.
 */
public class AffiliateLinkCleaner {

    // ---- JsonUrlEntity field names (X 12.19.1, verified from the dex) ----
    private static final String FIELD_URL_HTTPS = "b";
    private static final String FIELD_EXPANDED = "c";
    private static final String FIELD_DISPLAY = "d";
    private static final String FIELD_URL = "e";

    private static final Pattern AMAZON_HOST =
            Pattern.compile("(^|\\.)amazon\\.[a-z.]+$");
    private static final Pattern ASIN_IN_PATH =
            Pattern.compile(
                    "/(?:dp|gp/product|gp/aw/d|product)/([A-Z0-9]{10})(?=[/?#]|$)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern ASIN_OBIDOS =
            Pattern.compile("/exec/obidos/asin/([A-Z0-9]{10})", Pattern.CASE_INSENSITIVE);
    private static final Pattern SCID_AFFILIATE =
            Pattern.compile("(^|[_-])af([_-]|$)|aff", Pattern.CASE_INSENSITIVE);

    private static final Set<String> AFFILIATE_PARAMS = new HashSet<>();
    private static final Set<String> TRACKING_PARAMS = new HashSet<>();
    private static final Set<String> PRODUCT_PARAMS = new HashSet<>();
    private static final Set<String> SHORT_HOSTS = new HashSet<>();

    static {
        String[] affiliate = {
            "aff", "affiliate", "affiliate_id", "affiliateid", "aff_id",
            "affid", "affuid", "a8", "vc_url", "linkcode", "linkid",
            "affiliatelinkid",
        };
        for (String s : affiliate) AFFILIATE_PARAMS.add(s);

        String[] tracking = {
            "fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid",
            "twclid", "ttclid", "yclid", "li_fat_id", "mc_cid", "mc_eid",
            "igshid", "_ga", "_gl", "spm", "scm", "sc_e", "ref", "ref_", "referrer",
        };
        for (String s : tracking) TRACKING_PARAMS.add(s);

        String[] product = {
            "id", "item", "item_id", "itemid", "pid", "product",
            "product_id", "productid", "jan", "sku", "code", "goods",
            "goods_id", "shop", "shop_id", "color", "size", "variant",
            "quantity", "q", "keyword", "s", "k",
        };
        for (String s : product) PRODUCT_PARAMS.add(s);

        // Shorteners / affiliate redirectors: the destination (and its
        // affiliate payload) only exists behind a redirect.
        String[] shorts = {
            "amzn.to", "a.co", "amzn.asia", "link.amazon", "link.amazon.co.jp",
            "a.r10.to", "hb.afl.rakuten.co.jp", "transition.afl.rakuten.co.jp",
            "bit.ly", "tinyurl.com", "rb.gy", "ow.ly", "buff.ly",
            "cutt.ly", "is.gd", "goo.gl",
            "rpx.a8.net", "ck.jp.ap.valuecommerce.com", "h.accesstrade.net",
            "yahoo.jp", "app.yahoo.co.jp", "affiliate.shopping.yahoo.co.jp",
        };
        for (String s : shorts) SHORT_HOSTS.add(s);
    }

    private static final ConcurrentHashMap<String, String> RESOLVE_CACHE =
            new ConcurrentHashMap<>();

    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36";

    // ------------------------------------------------------------------
    // Entry point called from the patched parse method.
    // ------------------------------------------------------------------

    public static void clean(Object entity) {
        applyClean(entity, FIELD_EXPANDED, FIELD_URL, FIELD_URL_HTTPS, FIELD_DISPLAY);
    }

    /**
     * Entry point for the URT timeline URL model
     * (Lcom/twitter/model/json/timeline/urt/JsonTimelineUrl;), hooked
     * from its mapper's parse the same way. Verified against X 12.19.1:
     * a = expanded_url, b = url (t.co). The cleaned expanded URL is
     * written into both, so a tap on a URT link entry opens the clean
     * destination directly.
     */
    public static void cleanTimelineUrl(Object entity) {
        applyClean(entity, "a", "b", null, null);
    }

    /**
     * Entry point for the CORE UrlEntity hook
     * (com.twitter.model.core.entity.p1, X 12.19.1). Field mapping
     * verified from the focal text converter in the dex, which builds
     * com.x.models.text.UrlEntity(display=p1.g, expanded=p1.f,
     * url=p1.e): e = url (t.co), f = expanded_url, g = display_url.
     * Called at the end of p1's builder constructor, so every entity
     * the app builds — timeline, profile, search, detail — is cleaned
     * before anything renders or opens it. The JSON parse hooks above
     * never fire for post text links in 12.19.1 (the entities come
     * from the GraphQL-to-core conversion, not LoganSquare parsing),
     * which is why this constructor hook exists.
     */
    public static void cleanCoreUrlEntity(Object entity) {
        // Media entities share p1's constructor; exclude them by
        // TYPE, not by field values — their url/expanded fields
        // are attachment match keys and must never be rewritten,
        // whatever shape the URLs are in at construction time.
        if (entity == null || isMediaEntity(entity)) return;
        applyClean(entity, "f", "e", null, "g");
    }

    /**
     * Entry point for LINK CARD destinations
     * (com.twitter.model.json.unifiedcard.destinations.JsonUrlData,
     * X 12.19.1 — fields verified from its mapper: a = url /
     * vanity_url, b = full_url, c = tco_url). Unified cards carry
     * their own URL data, separate from the post text entities, so
     * the core-entity hook never sees them. The full destination is
     * cleaned/resolved and written into both URL fields; the t.co
     * field is left as-is (anything opening through it is redirected
     * by X's server, outside the app's control).
     */
    public static void cleanCardUrlData(Object entity) {
        try {
            if (entity == null) return;
            String a = getField(entity, "a");
            String b = getField(entity, "b");
            String candidate = (b != null && !b.isEmpty()) ? b : a;
            if (candidate == null || candidate.isEmpty()) return;
            // Local clean only, like the text-link path; background
            // resolution swaps a/b if the destination sits behind a
            // short/redirector host.
            String cleaned = cleanUrl(unwrapLocal(candidate));
            if (cleaned == null || cleaned.isEmpty()) return;
            setField(entity, "a", cleaned);
            setField(entity, "b", cleaned);
            if (isShortHost(cleaned)) {
                scheduleResolve(entity, "b", "a", null, null, candidate, cleaned);
            }
        } catch (Throwable ignored) {
            // Fail open, same as the other entry points.
        }
    }

    /**
     * Media placeholders (pic.x.com / pic.twitter.com) are NOT
     * links: the entity carrying one is the post's image/video
     * attachment, and its url field holds the t.co URL the app
     * matches the attachment by. Rewriting that field to the
     * expanded pic URL (the "no t.co hop" write every real link
     * gets) breaks the match, and the placeholder then renders
     * as a visible, tappable-but-dead text link in the timeline
     * (user report, 2026-11-29 — seen on plain short posts, not
     * just long ones). Media is never an affiliate link, so it
     * is excluded from cleaning entirely.
     */
    static boolean isMediaPlaceholder(String url) {
        // Plain string matching, no URI parsing: media URLs reach
        // the hooks in several shapes (with/without scheme, on
        // different fields), and a parsed-host check silently
        // misses the scheme-less ones — that miss is what let
        // 0.7.15 keep rewriting media entities even with the
        // guard in place (user's on-device A/B, 2026-11-29:
        // patch off = no pic links, patch on = pic links).
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains("://pic.x.com/")
                || u.contains("://pic.twitter.com/")
                || u.startsWith("pic.x.com/")
                || u.startsWith("pic.twitter.com/");
    }

    /** True when the object is a media entity (c0 or a subclass). */
    private static boolean isMediaEntity(Object entity) {
        try {
            Class<?> c = entity.getClass();
            while (c != null) {
                if (c.getName().equals(
                        "com.twitter.model.core.entity.c0")) {
                    return true;
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void applyClean(
            Object entity, String expandedField, String urlField,
            String urlHttpsField, String displayField) {
        try {
            if (entity == null) return;
            String expanded = getField(entity, expandedField);
            if (expanded == null || expanded.isEmpty()) return;
            if (isMediaPlaceholder(expanded)) return;
            // Belt and braces: if the URL field (not the expanded
            // one) carries the media placeholder, this entity is
            // media in a shape the expanded check didn't catch.
            String urlValue = urlField != null
                    ? getField(entity, urlField) : null;
            if (isMediaPlaceholder(urlValue)) return;

            // LOCAL cleaning only, synchronously: strip affiliate /
            // tracking parts and unwrap nested destinations — no
            // network on the parse/construction path, so timelines
            // and search no longer stall on short-link resolution
            // (user report, 2026-11-29). Writing the cleaned URL
            // into the url fields still removes the t.co hop for ALL
            // links, not just affiliate ones (Piko's "No shortened
            // URL" does the same with the raw expanded URL).
            String cleaned = cleanUrl(unwrapLocal(expanded));
            if (cleaned == null || cleaned.isEmpty()) return;
            writeCleaned(entity, expandedField, urlField, urlHttpsField,
                    displayField, expanded, cleaned);
            // If the destination is still behind a short/redirector
            // host, resolve it in the BACKGROUND and swap the fields
            // when it lands; nothing on the UI path waits for it.
            if (isShortHost(cleaned)) {
                scheduleResolve(entity, expandedField, urlField,
                        urlHttpsField, displayField, expanded, cleaned);
            }
        } catch (Throwable ignored) {
            // Fail open: a cleaning bug must never break link parsing.
        }
    }

    static void writeCleaned(
            Object entity, String expandedField, String urlField,
            String urlHttpsField, String displayField,
            String originalExpanded, String cleaned) {
        // Last-line defence, covering every caller (auto path,
        // background resolver swap, menu handler): a media
        // placeholder is never written anywhere.
        if (isMediaPlaceholder(originalExpanded)
                || isMediaPlaceholder(cleaned)) {
            return;
        }
        try {
            setField(entity, expandedField, cleaned);
            setField(entity, urlField, cleaned);
            if (urlHttpsField != null) setField(entity, urlHttpsField, cleaned);
            if (displayField != null && !cleaned.equals(originalExpanded)) {
                // Display form so the cleaned state is VISIBLE in the
                // timeline: a cleaned Amazon link shows as
                // "www.amazon.co.jp/dp/<ASIN>" with no "?..." tail.
                // ONLY when the URL actually changed: for untouched
                // links the API's own display stays. When we do write
                // it, mirror the API's own style — scheme stripped,
                // percent-escapes DECODED (readable Japanese, not a
                // %E3%82... wall) and truncated with an ellipsis —
                // because the app renders display_url in full in the
                // topic/detail views (user request, 2026-11-29:
                // 「URL短縮にしといて」).
                setField(entity, displayField, displayFor(cleaned));
            }
        } catch (Throwable ignored) {
            // Fail open: a cleaning bug must never break link parsing.
        }
    }

    private static String getField(Object entity, String name) {
        try {
            Field f = findField(entity.getClass(), name);
            if (f == null) return null;
            Object v = f.get(entity);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setField(Object entity, String name, String value) {
        try {
            Field f = findField(entity.getClass(), name);
            if (f != null) f.set(entity, value);
        } catch (Throwable ignored) {
        }
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Cleaning (port of the アフィリンク外し Space rules)
    // ------------------------------------------------------------------

    static String cleanUrl(String rawUrl) {
        if (rawUrl == null) return null;
        URI uri;
        try {
            uri = new URI(rawUrl);
        } catch (Exception e) {
            return rawUrl;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return rawUrl;
        }
        String host = uri.getHost();
        if (host == null) return rawUrl;
        host = host.toLowerCase(Locale.ROOT);
        if (host.equals("x.com") || host.equals("twitter.com") || host.equals("t.co")) {
            return rawUrl;
        }

        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        String rawQuery = uri.getRawQuery();

        if (AMAZON_HOST.matcher(host).find()) {
            Matcher m = ASIN_IN_PATH.matcher(path);
            if (!m.find()) {
                m = ASIN_OBIDOS.matcher(path);
                if (!m.find()) m = null;
            }
            if (m != null) {
                String asin = m.group(1).toUpperCase(Locale.ROOT);
                String hostOut = host;
                if (hostOut.startsWith("amazon.")) hostOut = "www." + hostOut;
                return "https://" + hostOut + "/dp/" + asin;
            }
            // No ASIN: drop Amazon affiliate/click params + generic ones.
            String kept = filterQuery(rawQuery, true);
            return rebuild(uri, cleanNestedParams(kept));
        }

        String kept = filterQuery(rawQuery, false);
        return rebuild(uri, cleanNestedParams(kept));
    }

    private static final Set<String> NESTED_CLEAN_PARAMS = new HashSet<>();

    static {
        String[] nestedClean = {
            "return_to", "returnto", "url", "u", "redirect", "redirect_url",
            "target", "dest", "destination", "continue",
        };
        for (String s : nestedClean) NESTED_CLEAN_PARAMS.add(s);
    }

    private static boolean isNestedCleanParam(String name) {
        if (NESTED_CLEAN_PARAMS.contains(name)) return true;
        // Prefixed forms like Amazon's "openid.return_to".
        for (String n : NESTED_CLEAN_PARAMS) {
            if (name.endsWith("." + n)) return true;
        }
        return false;
    }

    /**
     * Cleans URLs nested inside a query parameter. Amazon Associates
     * sign-in links hide the affiliate payload one level down:
     * /ap/signin?openid.return_to=<encoded URL with tag=...&linkId=...>
     * — the top-level filter cannot see it. When a known parameter's
     * decoded value is itself an http(s) URL, that inner URL is
     * cleaned recursively and re-encoded in place; if the inner URL
     * is unchanged, the parameter is left byte-identical.
     */
    private static String cleanNestedParams(String query) {
        if (query == null || query.isEmpty()) return query;
        String[] parts = query.split("&");
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq < 0) continue;
            String name = decode(parts[i].substring(0, eq))
                    .toLowerCase(Locale.ROOT);
            if (!isNestedCleanParam(name)) continue;
            String inner = decode(parts[i].substring(eq + 1));
            if (!inner.startsWith("http://") && !inner.startsWith("https://")) {
                continue;
            }
            String cleanedInner = cleanUrl(inner);
            if (cleanedInner != null && !cleanedInner.equals(inner)) {
                try {
                    parts[i] = parts[i].substring(0, eq + 1)
                            + java.net.URLEncoder.encode(cleanedInner, "UTF-8");
                    changed = true;
                } catch (Exception ignored) {
                }
            }
        }
        if (!changed) return query;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('&');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private static final int DISPLAY_MAX = 40;

    /**
     * The display_url form of a cleaned URL, mirroring the API's own
     * style: scheme stripped, percent-escapes decoded to readable
     * text, and anything longer than DISPLAY_MAX code points cut
     * with a trailing "…". Display only — the tap target keeps the
     * full encoded URL.
     */
    static String displayFor(String cleaned) {
        String s = cleaned.replaceFirst("^https?://", "");
        s = percentDecode(s);
        int count = s.codePointCount(0, s.length());
        if (count > DISPLAY_MAX) {
            int end = s.offsetByCodePoints(0, DISPLAY_MAX);
            s = s.substring(0, end) + "…";
        }
        return s;
    }

    /** Decodes %XX escapes as UTF-8; '+' is left as-is (path semantics). */
    private static String percentDecode(String s) {
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int i = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '%' && isHex(s, i + 1) && isHex(s, i + 2)) {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 3;
                } else {
                    byte[] b = String.valueOf(c).getBytes("UTF-8");
                    out.write(b, 0, b.length);
                    i++;
                }
            }
            return new String(out.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static boolean isHex(String s, int idx) {
        if (idx >= s.length()) return false;
        char c = s.charAt(idx);
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    private static String rebuild(URI uri, String keptQuery) {
        StringBuilder sb = new StringBuilder();
        sb.append(uri.getScheme()).append("://").append(uri.getRawAuthority());
        if (uri.getRawPath() != null) sb.append(uri.getRawPath());
        if (keptQuery != null && !keptQuery.isEmpty()) {
            sb.append('?').append(keptQuery);
        }
        if (uri.getRawFragment() != null) {
            sb.append('#').append(uri.getRawFragment());
        }
        return sb.toString();
    }

    /** Returns the query string with droppable params removed (order kept). */
    private static String filterQuery(String rawQuery, boolean amazon) {
        if (rawQuery == null || rawQuery.isEmpty()) return rawQuery;
        List<String> kept = new ArrayList<>();
        for (String part : rawQuery.split("&")) {
            String rawName = part;
            int eq = part.indexOf('=');
            if (eq >= 0) rawName = part.substring(0, eq);
            String name = decode(rawName);
            String value = eq >= 0 ? decode(part.substring(eq + 1)) : "";
            if (!isDroppable(name, value, amazon)) {
                kept.add(part);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) sb.append('&');
            sb.append(kept.get(i));
        }
        return sb.toString();
    }

    private static boolean isDroppable(String name, String value, boolean amazon) {
        String n = name.toLowerCase(Locale.ROOT);
        if (PRODUCT_PARAMS.contains(n)) return false;
        if (amazon) {
            if (n.equals("tag") || n.equals("th") || n.equals("psc")) return true;
            if (n.startsWith("pd_rd_") || n.startsWith("pf_rd_")) return true;
        }
        if (n.startsWith("utm_")) return true;
        if (AFFILIATE_PARAMS.contains(n)) return true;
        if (TRACKING_PARAMS.contains(n)) return true;
        if ((n.equals("scid") || n.equals("sc2id"))
                && SCID_AFFILIATE.matcher(value).find()) return true;
        return false;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        } catch (Exception e) {
            return s;
        }
    }

    // ------------------------------------------------------------------
    // Short-link resolution
    // ------------------------------------------------------------------

    private static boolean isShortHost(String url) {
        try {
            String host = new URI(url).getHost();
            return host != null
                    && SHORT_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Network-free part of resolution: repeatedly unwrap destinations
     * nested in query parameters (Yahoo's src / viewUrl chains) while
     * the host is a known redirector. Anything that still needs an
     * HTTP hop is left for the background resolver.
     */
    private static String unwrapLocal(String rawUrl) {
        String current = rawUrl;
        for (int i = 0; i < 4 && isShortHost(current); i++) {
            String unwrapped = unwrapNested(current);
            if (unwrapped == null) break;
            current = unwrapped;
        }
        return current;
    }

    // ------------------------------------------------------------------
    // Background resolution (never on the parse/UI path)
    // ------------------------------------------------------------------

    private static final java.util.Set<String> RESOLVE_IN_FLIGHT =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static volatile java.util.concurrent.ExecutorService resolveExecutor;

    private static java.util.concurrent.ExecutorService resolveExecutor() {
        if (resolveExecutor == null) {
            synchronized (AffiliateLinkCleaner.class) {
                if (resolveExecutor == null) {
                    resolveExecutor = java.util.concurrent.Executors
                            .newSingleThreadExecutor(r -> {
                                Thread t = new Thread(r, "affiliate-link-resolver");
                                t.setDaemon(true);
                                return t;
                            });
                }
            }
        }
        return resolveExecutor;
    }

    /**
     * Resolves a short/redirector URL off the UI path and swaps the
     * entity's fields when it lands — but only if the entity still
     * holds the locally cleaned value written synchronously (i.e.
     * nothing else has repurposed it in the meantime).
     */
    private static void scheduleResolve(
            Object entity, String expandedField, String urlField,
            String urlHttpsField, String displayField,
            String originalExpanded, String localCleaned) {
        if (!RESOLVE_IN_FLIGHT.add(originalExpanded)) return;
        try {
            resolveExecutor().execute(() -> {
                try {
                    String resolved = cleanUrl(resolveIfShort(originalExpanded));
                    if (resolved == null || resolved.isEmpty()
                            || resolved.equals(localCleaned)) return;
                    String current = getField(entity, expandedField);
                    if (!localCleaned.equals(current)) return;
                    writeCleaned(entity, expandedField, urlField,
                            urlHttpsField, displayField,
                            originalExpanded, resolved);
                } catch (Throwable ignored) {
                } finally {
                    RESOLVE_IN_FLIGHT.remove(originalExpanded);
                }
            });
        } catch (Throwable t) {
            RESOLVE_IN_FLIGHT.remove(originalExpanded);
        }
    }

    static String resolveIfShort(String rawUrl) {
        String host;
        try {
            host = new URI(rawUrl).getHost();
        } catch (Exception e) {
            return rawUrl;
        }
        if (host == null) return rawUrl;
        if (!SHORT_HOSTS.contains(host.toLowerCase(Locale.ROOT))) return rawUrl;

        String cached = RESOLVE_CACHE.get(rawUrl);
        if (cached != null) return cached;

        String resolved = followRedirects(rawUrl);
        // Cache failures too (as the original URL): these URLs are
        // immutable, so one resolution attempt per process is enough
        // and a dead short link cannot stall every timeline re-parse.
        RESOLVE_CACHE.put(rawUrl, resolved);
        return resolved;
    }

    private static final Pattern RAKUTEN_ITEM_URL =
            Pattern.compile("https://item\\.rakuten\\.co\\.jp/[^\"'<>&\\s]+");

    private static final Set<String> NESTED_URL_PARAMS = new HashSet<>();

    static {
        String[] nested = {"src", "viewurl", "url", "u", "redirect", "redirect_url", "target"};
        for (String s : nested) NESTED_URL_PARAMS.add(s);
    }

    private static String followRedirects(String start) {
        String current = start;
        for (int hop = 0; hop < 8; hop++) {
            // Redirectors that wrap the destination in a query param
            // (Yahoo: app.yahoo.co.jp's src, affiliate.shopping's
            // viewUrl) are unwrapped without any network hop — the
            // affiliate entry URL itself is never fetched.
            String unwrapped = unwrapNested(current);
            if (unwrapped != null) {
                current = unwrapped;
                continue;
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(2000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", USER_AGENT);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) return current;
                    if (location.startsWith("intent://")) {
                        // Yahoo's app deep link: the web destination
                        // rides in the browser fallback parameter.
                        String fallback = extractIntentFallback(location);
                        if (fallback == null) return current;
                        current = fallback;
                        continue;
                    }
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (code == 200 && isRakutenTransition(current)) {
                    // Rakuten's affiliate transition host answers 200
                    // with a landing page; the item URL is printed in
                    // the body (verified live 2026-11-29).
                    String item = extractRakutenItemUrl(readBodyLimited(conn));
                    if (item != null) return item;
                }
                return current;
            } catch (Exception e) {
                return current.equals(start) ? start : current;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return current;
    }

    /**
     * If the URL carries a nested destination in a known parameter
     * (src / viewUrl / url / ...), returns that destination,
     * URL-decoded as many times as needed (Yahoo double-encodes it).
     * Otherwise null.
     */
    private static String unwrapNested(String url) {
        String query;
        try {
            URI uri = new URI(url);
            // Only known redirector/entry hosts get unwrapped — a
            // product param named "url" on a real shop page must
            // never be mistaken for a wrapped destination.
            String host = uri.getHost();
            if (host == null
                    || !SHORT_HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
                return null;
            }
            query = uri.getRawQuery();
        } catch (Exception e) {
            return null;
        }
        if (query == null) return null;
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String name = decode(part.substring(0, eq)).toLowerCase(Locale.ROOT);
            if (!NESTED_URL_PARAMS.contains(name)) continue;
            String value = part.substring(eq + 1);
            for (int i = 0; i < 3; i++) {
                String decoded = decode(value);
                if (decoded.equals(value)) break;
                value = decoded;
            }
            if (value.startsWith("http://") || value.startsWith("https://")) {
                return value;
            }
        }
        return null;
    }

    private static String extractIntentFallback(String intentUrl) {
        String marker = "S.browser_fallback_url=";
        int i = intentUrl.indexOf(marker);
        if (i < 0) return null;
        String rest = intentUrl.substring(i + marker.length());
        int end = rest.indexOf(';');
        if (end >= 0) rest = rest.substring(0, end);
        String decoded = decode(rest);
        return (decoded.startsWith("http://") || decoded.startsWith("https://"))
                ? decoded : null;
    }

    private static boolean isRakutenTransition(String url) {
        try {
            String host = new URI(url).getHost();
            return host != null
                    && host.equalsIgnoreCase("transition.afl.rakuten.co.jp");
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractRakutenItemUrl(String body) {
        if (body == null) return null;
        Matcher m = RAKUTEN_ITEM_URL.matcher(body);
        return m.find() ? m.group() : null;
    }

    private static String readBodyLimited(HttpURLConnection conn) {
        InputStream in = null;
        try {
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
                if (total > 65536) break;
            }
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) { }
            }
        }
    }
}
