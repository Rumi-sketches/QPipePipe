package org.schabi.newpipe.qpipepipe.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_DECODING_FAILED
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_TIMEOUT
import com.google.android.exoplayer2.PlaybackException.ERROR_CODE_UNSPECIFIED
import com.google.android.exoplayer2.upstream.HttpDataSource.InvalidResponseCodeException
import org.schabi.newpipe.R
import org.schabi.newpipe.ktx.hasAssignableCause
import org.schabi.newpipe.player.Player
import org.schabi.newpipe.player.PlayerError
import org.schabi.newpipe.player.mediaitem.PlayerMediaItem
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * QPipePipe's recovery from playback errors that upstream's
 * [org.schabi.newpipe.player.PlayerErrorHandler] would stop on:
 *
 *  * network failures: reload at once, then after longer and longer waits, and say "No internet
 *    connection" instead of reporting a bug, see [recoverFromNetworkError]. Upstream reloads once
 *    and then pauses, so playback did not come back with the connection;
 *  * a decoder that fails mid-stream: rebuild the source once, see [recoverFromDecoderFailure].
 *
 * A 403 or 429 stays with upstream's handler, which drops the cached stream info and reloads
 * once since v5.7.0 (the fork had its own recovery for it until then).
 *
 * The error handler asks [handles] before its own dispatch and lets [recover] take the errors this
 * class owns; [showsNotice] picks the message when the error is not caught. The player
 * reaches the rest ([onPlaybackReady], [reloadIfWaiting], [cancelDelayedReload], [release])
 * through the handler's `playbackRecovery`.
 *
 * [reload] and [currentItem] are the player actions only its package can reach.
 */
class PlaybackRecovery(
    private val player: Player,
    private val reload: () -> Unit,
    private val currentItem: () -> PlayerMediaItem?,
) {
    // One recovery per item from a decoder that failed while decoding, so a stream the decoder
    // really can't decode stops playback instead of looping reload->fail.
    private val decoderRetry = OneRetryPerItem(DECODER_RETRY_WINDOW_MS)

    // Network failures in a row on the same queue item, with no playback getting ready in
    // between. Without a connection (a tunnel, no coverage in the car) every reload fails as
    // soon as DNS does, so the reloads wait longer and longer instead of looping reload->fail
    // with a toast and a notification each time.
    private var networkFailures = 0
    private var networkFailureItemUuid: String? = null
    private val retryHandler = Handler(Looper.getMainLooper())
    private val delayedReload = Runnable { reload() }
    private var reloadPending = false

    // Set by [recover] when the error it did not catch has a known cause, read once by
    // [showsNotice] right after: a missing connection that the network retries will try again.
    private var noticeToShow: PlaybackStopNotice? = null
    private val noConnectionNotice = PlaybackStopNotice.noConnection(player)

    /** Whether [recover] owns this error instead of the error handler's own dispatch. */
    fun handles(error: PlaybackException): Boolean = routeOf(error.errorCode, error) != null

    /**
     * Recover from an error that [handles] accepted.
     *
     * @return whether the error is caught: playback goes on without telling the user. When it
     * is not, the error handler tells the user ([showsNotice] first) and, for a decoder that
     * failed again, stops playback.
     */
    fun recover(error: PlaybackException): Boolean {
        noticeToShow = null
        return when (routeOf(error.errorCode, error)) {
            Route.NETWORK -> {
                val caught = recoverFromNetworkError()
                // The retries will try this source again, which is what the message promises.
                if (!caught && isNoConnection(error)) {
                    noticeToShow = noConnectionNotice
                }
                caught
            }

            // The decoder failed in the middle of the stream. A hardware decoder fails like this
            // when the system takes it back or its media process restarts (MediaCodec
            // DEAD_OBJECT), which says nothing about the stream: a new source gets a new decoder
            // and resumes at the same position.
            Route.DECODER -> recoverFromDecoderFailure()

            null -> false
        }
    }

    /**
     * Tell the user why playback stopped when [recover] did not catch an error with a known
     * cause (no connection). Otherwise another failure takes over, and a previous notice no
     * longer describes what happened.
     *
     * @return whether a notice was shown, in place of the bug report notification
     */
    fun showsNotice(error: PlayerError): Boolean {
        val notice = noticeToShow
        noticeToShow = null
        if (notice != null) {
            notice.show(error)
        } else {
            noConnectionNotice.dismiss()
        }
        return notice != null
    }

    /** Another failure took over, so the "No internet connection" notice no longer applies. */
    fun dismissNotice() {
        noticeToShow = null
        noConnectionNotice.dismiss()
    }

    /**
     * Rebuild the current source after a network failure: at once the first time, then after
     * longer and longer waits while the reloads keep failing on the same item, so playback comes
     * back by itself once the connection does.
     *
     * @return whether the failure repeats one the user was already told about
     */
    private fun recoverFromNetworkError(): Boolean {
        // The queue item is the one being loaded; the current item can still be the previous one.
        val item = player.playQueue?.item ?: currentItem()
        if (item?.uuid != networkFailureItemUuid) {
            networkFailureItemUuid = item?.uuid
            networkFailures = 0
        }
        val delayMs = networkRetryDelayMs(networkFailures)
        networkFailures++
        if (delayMs == 0L) {
            reloadNow()
        } else {
            Log.w(Player.TAG, "Network failure #$networkFailures, reloading in $delayMs ms")
            player.setRecovery()
            // A failure while a reload is already waiting replaces it instead of adding another.
            retryHandler.removeCallbacks(delayedReload)
            retryHandler.postDelayed(delayedReload, delayMs)
            reloadPending = true
        }
        return networkFailures > 1
    }

    /**
     * Playback got ready, so the network failures before it are over. The source can recover
     * without the delayed reload (the source manager retries a failed item by itself), and that
     * reload would then rebuild a source that is playing fine.
     */
    fun onPlaybackReady() {
        networkFailures = 0
        cancelDelayedReload()
        noConnectionNotice.dismiss()
    }

    /**
     * The user asked to play while a reload waits out a network failure: the failed source can't
     * play, so reload now instead of letting the press do nothing until the wait is over.
     */
    fun reloadIfWaiting() {
        if (reloadPending) {
            reload()
        }
    }

    /** Drop a delayed reload: another reload replaced it, or the player is going away. */
    fun cancelDelayedReload() {
        retryHandler.removeCallbacks(delayedReload)
        reloadPending = false
    }

    /** The player is going away: nothing is left to reload, and nothing will resume by itself. */
    fun release() {
        cancelDelayedReload()
        noConnectionNotice.dismiss()
    }

    private fun reloadNow() {
        player.setRecovery()
        reload()
    }

    /**
     * Rebuild the source after the decoder failed mid-stream, once per item: a second failure of
     * the same item soon after means a new decoder doesn't help.
     *
     * @return whether a recovery was started
     */
    private fun recoverFromDecoderFailure(): Boolean {
        val item = currentItem() ?: player.playQueue?.item
        if (!decoderRetry.tryRetry(item?.uuid, System.currentTimeMillis())) {
            return false
        }
        reloadNow()
        return true
    }

    /** The recoveries this class owns, by the error they answer. */
    internal enum class Route { NETWORK, DECODER }

    companion object {
        // A decoder that can't decode the stream fails again within seconds of the reload.
        private const val DECODER_RETRY_WINDOW_MS = 60_000L

        private const val NETWORK_RETRY_FIRST_DELAY_MS = 2_000L
        private const val NETWORK_RETRY_MAX_DELAY_MS = 10_000L

        /**
         * Which recovery answers an error with [errorCode] and cause chain [error], or null when
         * the error handler's own dispatch keeps it. A server refusing the request (403, 429,
         * also when only the direct cause's message says 403) is upstream's: retrying it on and
         * on would never get another answer.
         */
        @JvmStatic
        internal fun routeOf(errorCode: Int, error: Throwable): Route? = when (errorCode) {
            ERROR_CODE_IO_UNSPECIFIED,
            ERROR_CODE_IO_BAD_HTTP_STATUS,
            ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            ERROR_CODE_TIMEOUT,
            ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            ERROR_CODE_UNSPECIFIED -> if (isRefused(error)) null else Route.NETWORK

            ERROR_CODE_DECODING_FAILED -> Route.DECODER

            else -> null
        }

        /**
         * How long to wait before reloading after [previousFailures] network failures in a row:
         * nothing the first time, then 2, 4, 8 and from there on 10 seconds.
         */
        @JvmStatic
        fun networkRetryDelayMs(previousFailures: Int): Long {
            if (previousFailures <= 0) {
                return 0L
            }
            val doublings = (previousFailures - 1).coerceAtMost(30)
            return (NETWORK_RETRY_FIRST_DELAY_MS shl doublings)
                .coerceAtMost(NETWORK_RETRY_MAX_DELAY_MS)
        }

        /**
         * Whether playback failed because the device has no internet connection: the server
         * could not be resolved, reached or answered in time. A server that answers with an
         * error is not a missing connection.
         */
        @JvmStatic
        fun isNoConnection(error: Throwable): Boolean {
            if (error is PlaybackException && (
                    error.errorCode == ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                        || error.errorCode == ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                    )
            ) {
                return true
            }
            return error.hasAssignableCause(
                UnknownHostException::class.java,
                ConnectException::class.java,
                NoRouteToHostException::class.java,
                SocketTimeoutException::class.java
            )
        }

        /**
         * The message a media session (the car, the system media controls) shows while the
         * player holds [error].
         */
        @JvmStatic
        fun mediaSessionErrorMessage(context: Context, error: Throwable): String =
            context.getString(
                if (isNoConnection(error)) R.string.no_internet_connection
                else R.string.player_stream_failure
            )

        /**
         * Whether the server refused the media request with 403 Forbidden or 429 Too Many
         * Requests, the statuses upstream's handler recovers from.
         */
        @JvmStatic
        fun isRefused(error: Throwable): Boolean {
            if (error.cause?.message?.contains("Response code: 403") == true) {
                return true
            }
            var current: Throwable? = error
            while (current != null) {
                if (current is InvalidResponseCodeException &&
                    (current.responseCode == 403 || current.responseCode == 429)
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }
}
