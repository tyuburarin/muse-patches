package local.muse.patches.links

import local.muse.patches.MuseConstants.COMPATIBILITY_X
import local.muse.utils.extendWithBundled
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22c

private const val MENU_BUILDER_CLASS =
    "Lcom/twitter/tweet/action/legacy/g0;"
private const val MENU_LIST_FIELD =
    "Lcom/twitter/tweet/action/legacy/g0;->a:Ljava/util/List;"
private const val FILTER_CLASS =
    "Llocal/muse/extension/twitter/patches/links/MenuItemFilter;"

/**
 * The caret menu's item builder (same method the share-menu
 * buttons clone their item block into — it contains the plain
 * const-string "Debug" label of the ViewDebugDialog item). Near
 * its end it filters the built items by the per-context action
 * set, builds the final List and stores it into g0.a; that store
 * is the single choke point every item in this menu passes.
 */
internal object MenuListStoreFingerprint : Fingerprint(
    definingClass = MENU_BUILDER_CLASS,
    strings = listOf("Debug"),
)

/**
 * "Hide menu items" — ⋯メニューから不要な項目を消す.
 *
 * The user marked eight rows in the caret menu as unwanted
 * (2026-11-29 screenshot). Seven of them are items of this
 * builder; the finished list is run through
 * MenuItemFilter.withoutHidden just before it is stored, which
 * drops those actions (with their state variants: the follow /
 * mute / block rows stay gone when they flip to their
 * "undo" form). Reader Mode is NOT an item of this builder —
 * it is added by a different layer and is not covered here.
 */
@Suppress("unused")
val hideMenuItemsPatch =
    bytecodePatch(
        name = "Hide menu items",
        description = "投稿の「…」メニューから「役に立ちませんでした」「フォロー」「リストに追加/削除」「ミュート」「ブロック」「報告」「コミュニティノートをリクエスト」を消します（フォロー/ミュート/ブロックは解除側の表示も含む）。",
        default = true,
    ) {
        compatibleWith(COMPATIBILITY_X)

        extendWithBundled("extensions/muse-patches.dex")

        execute {
            val method = MenuListStoreFingerprint.method
            val code = method.instructions.toList()
            val storeIndex = code.indexOfLast {
                it.opcode == Opcode.IPUT_OBJECT &&
                    (it as? ReferenceInstruction)?.reference.toString() ==
                    MENU_LIST_FIELD
            }
            if (storeIndex < 0) {
                throw PatchException(
                    "Menu list store ($MENU_LIST_FIELD) not found in builder",
                )
            }
            val store = method.getInstruction<Instruction22c>(storeIndex)
            val listRegister = store.registerA
            method.addInstructions(
                storeIndex,
                """
                invoke-static {v$listRegister}, $FILTER_CLASS->withoutHidden(Ljava/util/List;)Ljava/util/List;
                move-result-object v$listRegister
                """.trimIndent(),
            )
        }
    }
