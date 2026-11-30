package local.muse.extension.twitter.patches.links;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Post-filter for the caret menu's item list, called from the
 * patched menu builder (Lcom/twitter/tweet/action/legacy/g0;)
 * right before the finished list is stored. Items whose action
 * the user marked as unwanted (screenshot, 2026-11-29) are
 * dropped; state variants of the same row (Follow/Unfollow/
 * ToggleFollow, Mute/Unmute, Block/Unblock, Report/ReportDsa)
 * are dropped together so the row stays gone in every state.
 *
 * The list elements are q1 items whose field {@code a} is the
 * action enum (Lcom/twitter/model/core/y;), so the enum's name
 * decides. Returns the original list instance when nothing was
 * removed. Fails open: any error returns the input untouched.
 */
public class MenuItemFilter {

    private static final Set<String> HIDDEN = new HashSet<>();

    static {
        String[] hidden = {
            "IDontLikeThisTweet",   // このポストは役に立ちませんでした
            "Follow", "Unfollow", "ToggleFollow",  // フォロー / 解除
            "AddRemoveFromList",     // リストに追加/削除
            "Mute", "Unmute",        // ミュート / 解除
            "Block", "Unblock",      // ブロック / 解除
            "Report", "ReportDsa",   // ポストを報告
            "RequestCommunityNote",  // コミュニティノートをリクエスト
        };
        for (String s : hidden) HIDDEN.add(s);
    }

    public static List<Object> withoutHidden(List<Object> items) {
        try {
            if (items == null || items.isEmpty()) return items;
            ArrayList<Object> kept = null;
            for (int i = 0; i < items.size(); i++) {
                Object item = items.get(i);
                if (isHidden(item)) {
                    if (kept == null) {
                        kept = new ArrayList<>(items.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(item);
                }
            }
            return kept != null ? kept : items;
        } catch (Throwable t) {
            return items;
        }
    }

    private static boolean isHidden(Object item) {
        try {
            if (item == null) return false;
            Field f = findField(item.getClass(), "a");
            if (f == null) return false;
            Object action = f.get(item);
            return action instanceof Enum
                    && HIDDEN.contains(((Enum<?>) action).name());
        } catch (Throwable t) {
            return false;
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
