package org.schabi.newpipe.qpipepipe.player

import android.content.Context
import androidx.annotation.StringRes
import org.schabi.newpipe.R
import org.schabi.newpipe.error.ErrorPresentation
import org.schabi.newpipe.error.ErrorResolver

/** Why a queue item can't be played, in words for the user. */
object UnplayableReason {

    // Upstream's messages that say something failed, but not why this video can't be played.
    private val GENERIC_MESSAGES = setOf(
        R.string.error_snackbar_message,
        R.string.parsing_error,
        R.string.network_error,
    )

    /**
     * The reason as shown, worded as upstream's error panel words it (a block by the service's
     * anti-bot protection names the service); "This video can't be played" when no error says
     * why, see [of].
     */
    @JvmStatic
    fun message(context: Context, errors: List<Throwable>): String =
        reason(errors)?.getMessage(context) ?: context.getString(R.string.unplayable_video)

    /**
     * The reason the extractor gave in [errors] (removed, private, age-restricted, blocked in
     * the country...), looked up in the whole cause chain since the player wraps it; when none of
     * them says why, as with a video YouTube removed (the extractor only reports an invalid
     * player response), a plain "This video can't be played".
     */
    @StringRes
    @JvmStatic
    fun of(errors: List<Throwable>): Int = reason(errors)?.messageId ?: R.string.unplayable_video

    private fun reason(errors: List<Throwable>): ErrorPresentation? {
        for (error in errors) {
            var cause: Throwable? = error
            while (cause != null) {
                val presentation = ErrorResolver.resolve(cause)
                if (presentation.messageId !in GENERIC_MESSAGES) {
                    return presentation
                }
                cause = cause.cause.takeIf { it !== cause }
            }
        }
        return null
    }
}
