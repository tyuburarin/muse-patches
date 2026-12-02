package local.muse.patches.textselection

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import local.muse.patches.MuseConstants.COMPATIBILITY_X
import local.muse.patches.entity.entityGenerator
import local.muse.utils.extendWithBundled

/**
 * Forces native text selection on the detail (focal) screen's ORIGINAL
 * post text.
 *
 * Verified against X 12.19.1: the focal text-content delegate
 * (tweetview/focal/ui/textcontent/f) holds the main text in a real
 * TextView (its field c) set through f(CharSequence). X enables
 * selection there and then installs LinkMovementMethod, which leaves
 * long-press selection dead; the extension re-asserts the selectable
 * state together with a hybrid movement method (ArrowKeyMovementMethod
 * for selection plus explicit ClickableSpan tap dispatch — plain
 * ArrowKey left link taps dead, because TextView's own span-click
 * fallback only covers auto-linked text).
 *
 * The TRANSLATED body cannot be covered this way: a tint probe build
 * (0.7.21) proved on device that in the translated state no TextView
 * carries the body text — it is drawn by the custom rich-text renderer,
 * like timeline text (also a custom-drawn view). Translated text is
 * selected instead in the "テキストを選択" share-menu dialog, which
 * presents the displayed text in a native selectable TextView.
 */
private val focalTextSetFingerprint = Fingerprint(
    definingClass = "Lcom/twitter/tweetview/focal/ui/textcontent/f;",
    name = "f",
    parameters = listOf("Ljava/lang/CharSequence;"),
    returnType = "V",
)

private val EXTENSION_CLASS =
    "Llocal/muse/extension/twitter/patches/nativeFeatures/DisplayedTranslation;"

@Suppress("unused")
val textSelectionPatch =
    bytecodePatch(
        name = "Selectable post text (detail)",
        description = "Makes the original post text on the detail screen selectable with a long press, so any part of it can be copied; link and mention taps keep working via a hybrid movement method. The translated text is drawn by a custom renderer and cannot be selected in place; long-press the post (or use the 'テキストを選択' share-menu entry) to select it in a dialog instead.",
        default = true,
    ) {
        compatibleWith(COMPATIBILITY_X)

        extendWithBundled("extensions/muse-patches.dex")

        dependsOn(entityGenerator)

        execute {
            focalTextSetFingerprint.method.addInstructions(
                0,
                "invoke-static {p0}, $EXTENSION_CLASS->forceFocalSelectable(Ljava/lang/Object;)V",
            )
        }
    }
