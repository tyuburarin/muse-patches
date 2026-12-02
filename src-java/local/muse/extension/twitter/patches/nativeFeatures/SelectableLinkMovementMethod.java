package local.muse.extension.twitter.patches.nativeFeatures;

import android.text.Layout;
import android.text.Spannable;
import android.text.method.ArrowKeyMovementMethod;
import android.text.style.ClickableSpan;
import android.view.MotionEvent;
import android.widget.TextView;

/**
 * Movement method for the detail screen's post text, which must support
 * BOTH native long-press selection and tap-to-open links.
 *
 * Why neither stock method works (all verified on X 12.19.1 / device):
 *  - LinkMovementMethod (what X installs): long-press selection is dead.
 *  - ArrowKeyMovementMethod (what AOSP pairs with selectable text):
 *    selection works, but taps on entity spans never open anything —
 *    TextView's own span-click fallback only fires for auto-linked text
 *    (autoLinkMask != 0), and tweet text carries entity spans instead.
 *    A tap then just places the selection on the link text.
 *
 * This hybrid keeps ArrowKeyMovementMethod as the base (selection,
 * cursor, drag handles untouched) and adds LinkMovementMethod's one
 * missing piece: a quick, stationary ACTION_UP on a ClickableSpan
 * dispatches the span's click. A long-press release never reaches this
 * code — TextView discards the UP after a handled long press before
 * the movement method sees it — and the duration check below is a
 * second guard.
 */
public class SelectableLinkMovementMethod extends ArrowKeyMovementMethod {

    private static SelectableLinkMovementMethod instance;

    public static synchronized SelectableLinkMovementMethod getInstance() {
        if (instance == null) instance = new SelectableLinkMovementMethod();
        return instance;
    }

    @Override
    public boolean onTouchEvent(TextView widget, Spannable buffer, MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_UP
                && event.getEventTime() - event.getDownTime() < 300) {
            int x = (int) event.getX();
            int y = (int) event.getY();
            x -= widget.getTotalPaddingLeft();
            y -= widget.getTotalPaddingTop();
            x += widget.getScrollX();
            y += widget.getScrollY();
            Layout layout = widget.getLayout();
            if (layout != null) {
                int line = layout.getLineForVertical(y);
                int off = layout.getOffsetForHorizontal(line, x);
                ClickableSpan[] spans = buffer.getSpans(off, off, ClickableSpan.class);
                if (spans.length == 0 && off > 0) {
                    spans = buffer.getSpans(off - 1, off, ClickableSpan.class);
                }
                if (spans.length > 0) {
                    spans[0].onClick(widget);
                    return true;
                }
            }
        }
        return super.onTouchEvent(widget, buffer, event);
    }
}
