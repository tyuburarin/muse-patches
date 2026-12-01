package local.muse.extension.twitter.patches.nativeFeatures;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

import local.muse.extension.crimera.PikoUtils;
import local.muse.extension.twitter.entity.Media;
import local.muse.extension.twitter.entity.Tweet;

public class ButtonPressHandler {

    private static final String TAG_COPY = "CopyPostText";
    private static final String TAG_SAVE = "SaveToMuse";
    private static final String TAG_CLEAN = "CleanAffiliateLink";
    private static final String TAG_SELECT = "SelectPostText";

    public static boolean isButtonPressed(Object buttonPressed) {
        String tag = String.valueOf(buttonPressed);
        return TAG_COPY.equals(tag) || TAG_SAVE.equals(tag) || TAG_CLEAN.equals(tag)
                || TAG_SELECT.equals(tag);
    }

    public static void buttonPressAction(Context context, Object buttonPressed, Object tweetObject) {
        buttonPressAction(context, buttonPressed, tweetObject, null);
    }

    public static void buttonPressAction(Context context, Object buttonPressed, Object tweetObject, View source) {
        String tag = String.valueOf(buttonPressed);
        try {
            PikoUtils.init(context);
            Tweet tweet = new Tweet(tweetObject);
            if (TAG_COPY.equals(tag)) {
                copyPostText(context, tweet, source);
            } else if (TAG_SELECT.equals(tag)) {
                showSelectableTextDialog(context, tweet, source);
            } else if (TAG_SAVE.equals(tag)) {
                forwardToSpace(context, tweet);
            } else if (TAG_CLEAN.equals(tag)) {
                // Works on the raw tweet item: the URL entities are
                // collected reflectively from its object graph.
                local.muse.extension.twitter.patches.links.AffiliateMenuHandler
                        .onCleanLinkPressed(context, tweetObject);
            }
        } catch (Exception e) {
            Log.e("MusePatches", "share menu action failed", e);
        }
    }

    private static void copyPostText(Context context, Tweet tweet, View source) throws Exception {
        String translated = null;
        try {
            translated = DisplayedTranslation.getText(tweet.getTweetId(), source);
        } catch (Exception ignored) {
        }
        String payload = buildCopyPayload(tweet, translated);
        if (payload == null) {
            Toast.makeText(context, "コピーできる内容がありません", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager clipboard =
                (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("Post", payload));
        Toast.makeText(context, "コピーしました", Toast.LENGTH_SHORT).show();
    }

    /**
     * Opens the displayed post text (the translation when one is shown, the
     * original otherwise) in a dialog whose TextView supports native
     * long-press selection. This is the route for translated text: on the
     * detail screen it is drawn by X's custom rich-text renderer, so it
     * cannot be made selectable in place.
     */
    private static void showSelectableTextDialog(Context context, Tweet tweet, View source)
            throws Exception {
        String text = null;
        try {
            text = DisplayedTranslation.getText(tweet.getTweetId(), source);
        } catch (Exception ignored) {
        }
        if (text == null || text.trim().isEmpty()) text = tweet.getText();
        if (text == null || text.trim().isEmpty()) {
            Toast.makeText(context, "表示できるテキストがありません", Toast.LENGTH_SHORT).show();
            return;
        }
        showSelectDialog(context, text);
    }

    /** Shows the テキストを選択 dialog for an already-resolved body text.
     *  Also called from the focal long-press handler in
     *  DisplayedTranslation. */
    public static void showSelectDialog(Context context, String text) {
        Activity activity = unwrapActivity(context);
        if (activity == null || activity.isFinishing()) {
            // No window to attach a dialog to: fall back to a full copy.
            ClipboardManager clipboard =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Post", text));
                Toast.makeText(context, "全文をコピーしました", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        final String body = text;
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        TextView textView = new TextView(activity);
        textView.setText(body);
        textView.setTextIsSelectable(true);
        textView.setTextSize(16);
        textView.setPadding(pad, pad / 2, pad, pad / 2);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(textView);
        new AlertDialog.Builder(activity)
                .setTitle("テキストを選択")
                .setView(scroll)
                .setNeutralButton("全文コピー", (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Post", body));
                        Toast.makeText(activity, "コピーしました", Toast.LENGTH_SHORT).show();
                    }
                })
                .setPositiveButton("閉じる", null)
                .show();
    }

    private static Activity unwrapActivity(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) return (Activity) current;
            current = ((ContextWrapper) current).getBaseContext();
        }
        return current instanceof Activity ? (Activity) current : null;
    }

    private static void forwardToSpace(Context context, Tweet tweet) throws Exception {
        Long id = tweet.getTweetId();
        if (id == null) return;
        String postUrl = "https://x.com/i/status/" + id;
        ClipboardManager clipboard =
                (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("Post URL", postUrl));
        Toast.makeText(context, "ポストのURLをコピーしました", Toast.LENGTH_SHORT).show();
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("hatch://space/xposutozhi-kichang"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (RuntimeException e) {
            // Keep the copied URL available even if Muse cannot handle the link.
            Log.e("MusePatches", "could not open Muse space; post URL is copied", e);
            Toast.makeText(context, "Museを開けませんでした。URLはコピー済みです",
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** Pixel area of a "WxH" resolution string, or -1 when unparseable. */
    private static long resolutionArea(String resolution) {
        if (resolution == null) return -1;
        int x = resolution.indexOf('x');
        if (x <= 0) return -1;
        try {
            long w = Long.parseLong(resolution.substring(0, x).trim());
            long h = Long.parseLong(resolution.substring(x + 1).trim());
            return w * h;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String buildCopyPayload(Tweet tweet, String translated) throws Exception {
        StringBuilder sb = new StringBuilder();

        // Author line.
        try {
            String name = tweet.getTweetProfileName();
            String handle = tweet.getTweetUsername();
            if (name != null && handle != null) {
                sb.append(name).append('@').append(handle);
                Long id = tweet.getTweetId();
                if (id != null) {
                    long epochMs = (id >> 22) + 1288834974657L;
                    String when = new SimpleDateFormat("M/d HH:mm", Locale.US)
                            .format(new Date(epochMs));
                    sb.append(' ').append(when);
                }
                sb.append('\n');
            }
        } catch (Exception ignored) {
        }

        // Tweet#getText() returns the long (note tweet) text when present,
        // otherwise the regular text, with t.co / pic.x.com links stripped.
        String text = translated == null ? tweet.getText() : translated
                .replaceAll("pic\\.x\\.com/\\S+", "")
                .replaceAll("https?://t\\.co/\\S+", "");
        boolean hasText = text != null && !text.trim().isEmpty();
        if (hasText) {
            sb.append(text);
        }

        // Media URLs, one per line. A video media item expands to one entry
        // per resolution variant; copy only the highest-resolution variant.
        // Image groups hold a single entry and are copied as before.
        boolean hasMedia = false;
        try {
            ArrayList<ArrayList<Media>> mediaGroups = tweet.getMediaList();
            for (ArrayList<Media> group : mediaGroups) {
                if (group == null || group.isEmpty()) continue;
                Media first = group.get(0);
                if (first != null && first.type == 1) {
                    Media best = null;
                    long bestArea = -1;
                    for (Media media : group) {
                        if (media == null || media.url == null || media.url.isEmpty()) continue;
                        long area = resolutionArea(media.resolution);
                        if (best == null || area > bestArea) {
                            best = media;
                            bestArea = area;
                        }
                    }
                    if (best != null) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(best.url);
                        hasMedia = true;
                    }
                    continue;
                }
                for (Media media : group) {
                    if (media.url == null || media.url.isEmpty()) continue;
                    String url = media.type == 0 ? media.url.split("\\?")[0] : media.url;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(url);
                    hasMedia = true;
                }
            }
        } catch (Exception ignored) {
        }

        if (!hasText && !hasMedia) return null;
        return sb.toString();
    }
}
