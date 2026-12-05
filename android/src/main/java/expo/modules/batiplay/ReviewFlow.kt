package expo.modules.batiplay

import android.app.Activity
import com.google.android.play.core.review.ReviewManagerFactory
import expo.modules.kotlin.exception.CodedException
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Google Play's in-app review: asks for the flow, shows it, and answers once it is closed. */
internal suspend fun requestReview(activity: Activity): Boolean {
  val manager = ReviewManagerFactory.create(activity)
  val info = suspendCoroutine { next -> manager.requestReviewFlow().addOnCompleteListener { next.resume(it) } }
  if (!info.isSuccessful) throw CodedException("E_PLAY_REVIEW", info.exception?.message, info.exception)
  suspendCoroutine { next ->
    manager.launchReviewFlow(activity, info.result).addOnCompleteListener { next.resume(it) }
  }
  return true
}
