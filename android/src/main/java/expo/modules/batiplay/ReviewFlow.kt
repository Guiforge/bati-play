package expo.modules.batiplay

import android.app.Activity
import com.google.android.play.core.review.ReviewManagerFactory
import expo.modules.kotlin.exception.CodedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val REVIEW_TIMEOUT_MS = 60_000L

/**
 * Google Play's in-app review: asks for the flow, shows it, and answers once it is closed. False
 * when Play never answers (the activity died under it): the caller awaits this behind a screen.
 */
internal suspend fun requestReview(activity: Activity): Boolean =
  withTimeoutOrNull(REVIEW_TIMEOUT_MS) {
    val manager = ReviewManagerFactory.create(activity)
    val info =
      suspendCancellableCoroutine { next ->
        manager.requestReviewFlow().addOnCompleteListener { next.resume(it) }
      }
    if (!info.isSuccessful) throw CodedException("E_PLAY_REVIEW", info.exception?.message, info.exception)
    // The review flow draws on the activity: the main thread.
    withContext(Dispatchers.Main) {
      suspendCancellableCoroutine { next ->
        manager.launchReviewFlow(activity, info.result).addOnCompleteListener { next.resume(it) }
      }
    }
    true
  } ?: false
