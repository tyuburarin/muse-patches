package local.muse.patches.textselection

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import local.muse.patches.MuseConstants.COMPATIBILITY_X
import local.muse.patches.entity.entityGenerator
import local.muse.utils.extendWithBundled

/**
 * Forces native text selection on the detail (focal) screen's post text.
 *
 * Verified against X 12.19.1: the focal text-content delegate
 * (tweetview/focal/ui/textcontent/f) holds the main text in a real TextView
 * (its field c) set through f(CharSequence), and the focal translation
 * renderers (translation/f0 standard, translation/b Grok) display the
 * translated text in a TextView of their own. The hooks only add a deferred
 * setTextIsSelectable(true) call in the extension; X's rendering, movement
 * method and link handling are left untouched. Timeline text is drawn by a
 * custom View (TextContentView) and cannot be made selectable this way.
 */
private val focalTextSetFingerprint = Fingerprint(
    definingClass = "Lcom/twitter/tweetview/focal/ui/textcontent/f;",
    name = "f",
    parameters = listOf("Ljava/lang/CharSequence;"),
    returnType = "V",
)

private class TranslationRenderFingerprint(type: String) : Fingerprint(
    definingClass = type,
    name = "invoke",
    parameters = listOf("Ljava/lang/Object;"),
    returnType = "Ljava/lang/Object;",
)

/**
 * Every focal translated body text is applied through
 * translation/util/e.c(CharSequence) (a crossfade helper holding the
 * body TextView(s) inside its callback objects). The render delegates'
 * own TextViews turned out to be caption labels only, so the body is
 * forced from here instead.
 */
private val translationBodyApplyFingerprint = Fingerprint(
    definingClass = "Lcom/twitter/translation/util/e;",
    name = "c",
    parameters = listOf("Ljava/lang/CharSequence;"),
    returnType = "V",
)

private val EXTENSION_CLASS =
    "Llocal/muse/extension/twitter/patches/nativeFeatures/DisplayedTranslation;"

@Suppress("unused")
val textSelectionPatch =
    bytecodePatch(
        name = "Selectable post text (detail)",
        description = "Makes the post text on the detail screen (original and translated) selectable with a long press, so any part of it can be copied. Timeline text is drawn by a custom view and is not covered.",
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
            listOf(
                "Lcom/twitter/tweetview/focal/ui/translation/f0;",
                "Lcom/twitter/tweetview/focal/ui/translation/b;",
            ).forEach { type ->
                TranslationRenderFingerprint(type).method.addInstructions(
                    0,
                    "invoke-static {p0, p1}, $EXTENSION_CLASS->forceTranslationSelectable(Ljava/lang/Object;Ljava/lang/Object;)V",
                )
            }
            translationBodyApplyFingerprint.method.addInstructions(
                0,
                "invoke-static {p0}, $EXTENSION_CLASS->forceTranslationBodySelectable(Ljava/lang/Object;)V",
            )
        }
    }
