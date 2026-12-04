package app.morphe.patches.youtube.player.learnmode

import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patches.shared.captions.baseAutoCaptionsPatch
import app.morphe.patches.youtube.utils.compatibility.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.patches.youtube.utils.playercontrols.addTopControl
import app.morphe.patches.youtube.utils.playercontrols.injectControl
import app.morphe.patches.youtube.utils.playercontrols.playerControlsPatch
import app.morphe.patches.youtube.video.information.videoInformationPatch
import app.morphe.util.ResourceGroup
import app.morphe.util.copyResources

private val learnModeResourcePatch = resourcePatch {
    dependsOn(playerControlsPatch)

    execute {
        // Ikon tombol ":" (tipis + tebal)
        copyResources(
            "youtube/learnmode/default",
            ResourceGroup(
                resourceDirectoryName = "drawable",
                "morphe_learn_mode.xml",
                "morphe_learn_mode_bold.xml",
            ),
        )
        // Kamus offline KataKlik (res/raw/morphe_learn_dict.tsv)
        copyResources(
            "youtube/learnmode",
            ResourceGroup(
                resourceDirectoryName = "raw",
                "morphe_learn_dict.tsv",
            ),
        )
    }
}

private const val EXTENSION_BUTTON_DESCRIPTOR =
    "Lapp/morphe/extension/youtube/videoplayer/LearnModeButton;"

@Suppress("unused")
val learnModePatch = bytecodePatch(
    name = "KataKlik learn mode",
    description = "Adds a ':' toggle in the player controls (long press = settings). When ON in landscape, " +
            "English captions become tappable for offline Indonesian translation. YouTube captions stay off.",
) {
    dependsOn(
        learnModeResourcePatch,
        playerControlsPatch,
        videoInformationPatch,
        // Hook "caption otomatis": dipakai agar caption bawaan YouTube mati saat mode belajar ON.
        baseAutoCaptionsPatch,
    )

    compatibleWith(COMPATIBILITY_YOUTUBE)

    execute {
        // Semua hook bytecode sudah disediakan playerControlsPatch + videoInformationPatch.
        // Patch ini hanya mendaftarkan tombol sebagai kontrol atas pemutar.
        injectControl(EXTENSION_BUTTON_DESCRIPTOR)
    }

    finalize {
        addTopControl(
            "youtube/learnmode/shared",
            "@+id/morphe_learn_mode_button",
            "@+id/morphe_learn_mode_button"
        )
    }
}
