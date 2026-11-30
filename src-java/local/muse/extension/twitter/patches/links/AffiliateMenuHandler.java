package local.muse.extension.twitter.patches.links;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Handler for the 「アフィ外して開く」 item in the post ⋯ (caret)
 * menu, registered through the bundle's share-menu framework
 * (action name "CleanAffiliateLink") and dispatched from
 * ButtonPressHandler with the menu's Context and the raw tweet
 * item object.
 *
 * The tweet's URL entities (com.twitter.model.core.entity.p1:
 * e = url / t.co, f = expanded_url, g = display_url — the layout
 * AffiliateLinkCleaner cleans at construction time) hang off the
 * core Tweet inside the item's object graph, so they are collected
 * by a bounded reflective walk: any object whose String field
 * {@code f} holds an http(s) URL counts as a URL entity.
 *
 * On tap the work runs OFF the UI thread: every URL entity is
 * fully resolved (short/redirector hosts followed for real this
 * time — the user explicitly asked for this link) and cleaned
 * with the same rules as the automatic path, the result is
 * written back into the entity (so the post itself is fixed too),
 * and the first openable destination is opened. Fails open: any
 * error just shows a toast and leaves the app untouched.
 */
public class AffiliateMenuHandler {

    public static void onCleanLinkPressed(Context context, Object tweetObject) {
        try {
            List<Object> entities = collectUrlEntities(tweetObject);
            if (entities.isEmpty()) {
                Toast.makeText(context, "このポストにリンクはありません",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            Thread worker = new Thread(() -> {
                String target = null;
                for (Object entity : entities) {
                    try {
                        String expanded = getStringField(entity, "f");
                        if (AffiliateLinkCleaner.isMediaPlaceholder(expanded)) {
                            // Image/video attachment: never cleaned
                            // (its url field is the attachment match
                            // key) and never opened.
                            continue;
                        }
                        if (expanded == null || expanded.isEmpty()) continue;
                        String full = AffiliateLinkCleaner.cleanUrl(
                                AffiliateLinkCleaner.resolveIfShort(expanded));
                        if (full == null || full.isEmpty()) continue;
                        AffiliateLinkCleaner.writeCleaned(
                                entity, "f", "e", null, "g", expanded, full);
                        if (target == null && isOpenable(full)) {
                            target = full;
                        }
                    } catch (Throwable ignored) {
                        // One bad entity must not stop the others.
                    }
                }
                if (target != null) {
                    openUrl(context, target);
                } else {
                    toastOnMain(context, "開けるリンクがありません");
                }
            }, "affiliate-menu-open");
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable ignored) {
            // Fail open: the menu must never crash the app.
        }
    }

    /**
     * Bounded breadth-first walk of the tweet item's object graph
     * (app classes only, depth &le; 6, &le; 1000 nodes). Arrays and
     * Lists are descended into; an element counts as a URL entity
     * when it has a String {@code f} field holding an http(s) URL
     * (the p1 layout — media entities share it and are collected
     * too; they are cleaned in place but never opened).
     *
     * The real path in 12.19.1 is five edges long — Tweet →
     * g1/k1 → entity/i1 → i1.a (entity/s) → s.a (the entity List)
     * → p1 — so the first version's depth-4 walk stopped one level
     * short and reported "no links" on posts that plainly have
     * them (user report, 2026-11-29). The i1/s holders also get a
     * direct shortcut below, so the entities are picked up the
     * moment either holder is visited, whatever the depth.
     */
    private static List<Object> collectUrlEntities(Object root) {
        List<Object> out = new ArrayList<>();
        if (root == null) return out;
        Set<Object> seen =
                Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Object> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        queue.add(root);
        depths.add(0);
        seen.add(root);
        int nodes = 0;
        while (!queue.isEmpty() && nodes < 1000) {
            Object current = queue.poll();
            int depth = depths.poll();
            nodes++;
            maybeAdd(current, out);
            collectFromEntityHolder(current, out);
            if (depth >= 6) continue;
            try {
                if (current.getClass().isArray()) {
                    int n = Array.getLength(current);
                    for (int i = 0; i < n; i++) {
                        Object e = Array.get(current, i);
                        if (e != null && seen.add(e)) {
                            queue.add(e);
                            depths.add(depth + 1);
                        }
                    }
                } else if (current instanceof List) {
                    for (Object e : (List<?>) current) {
                        if (e != null && seen.add(e)) {
                            queue.add(e);
                            depths.add(depth + 1);
                        }
                    }
                } else if (current.getClass().getName().startsWith("com.twitter.")) {
                    Class<?> c = current.getClass();
                    while (c != null && c.getName().startsWith("com.twitter.")) {
                        for (Field f : c.getDeclaredFields()) {
                            try {
                                f.setAccessible(true);
                                Object v = f.get(current);
                                if (v != null
                                        && !v.getClass().isPrimitive()
                                        && seen.add(v)) {
                                    queue.add(v);
                                    depths.add(depth + 1);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        c = c.getSuperclass();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /**
     * Direct read of the known entity holders:
     * entity/i1.a is entity/s, and entity/s.a is the entity List.
     */
    private static void collectFromEntityHolder(Object current, List<Object> out) {
        try {
            String cn = current.getClass().getName();
            Object holder = null;
            if (cn.equals("com.twitter.model.core.entity.i1")) {
                Field a = findField(current.getClass(), "a");
                if (a != null) holder = a.get(current);
            } else if (cn.equals("com.twitter.model.core.entity.s")) {
                holder = current;
            }
            if (holder == null) return;
            Field a = findField(holder.getClass(), "a");
            if (a == null) return;
            Object list = a.get(holder);
            if (list instanceof List) {
                for (Object e : (List<?>) list) {
                    maybeAdd(e, out);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void maybeAdd(Object element, List<Object> out) {
        if (element == null) return;
        if (element.getClass().getName().startsWith("java.")) return;
        String f = getStringField(element, "f");
        if (f == null) return;
        if (f.startsWith("http://") || f.startsWith("https://")) {
            out.add(element);
        }
    }

    /** Media and X-internal destinations are cleaned but not opened. */
    private static boolean isOpenable(String url) {
        try {
            String host = new URI(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return !host.equals("x.com")
                    && !host.equals("twitter.com")
                    && !host.equals("t.co")
                    && !host.equals("pic.x.com");
        } catch (Exception e) {
            return false;
        }
    }

    private static void openUrl(Context context, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable t) {
            toastOnMain(context, "開けませんでした");
        }
    }

    private static void toastOnMain(Context context, String message) {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String getStringField(Object obj, String name) {
        try {
            Field f = findField(obj.getClass(), name);
            if (f == null) return null;
            Object v = f.get(obj);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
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
}
