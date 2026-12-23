package expo.modules.batiplay

import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Google Play for Bati: Play Billing and Play In-App Review, behind five calls. The product ids
 * come from JavaScript, and so does every decision about what an entitlement unlocks: this module
 * only talks to the store. It is cloned into the app by the Play build and by nothing else.
 *
 * `launchPurchase` answers true when the purchase went through (or is pending), false when the
 * user backed out, and throws on any other failure. A pending purchase answers true too: the
 * entitlement is read from `queryPurchases` (which marks it pending), never from this answer. Every call throws when the store cannot be
 * reached, so the caller falls back to what it last knew.
 */
class BatiPlayModule : Module() {
  private val mutex = Mutex()
  private var client: BillingClient? = null

  private val slot = PurchaseSlot()

  // The details the last query returned, by id: a purchase needs the object, not the id.
  private val details = ConcurrentHashMap<String, ProductDetails>()

  private val listener =
    PurchasesUpdatedListener { result, _ ->
      val waiting = slot.take()
      when (result.responseCode) {
        BillingClient.BillingResponseCode.OK -> waiting?.complete(true)
        BillingClient.BillingResponseCode.USER_CANCELED -> waiting?.complete(false)
        else -> waiting?.completeExceptionally(fail("purchase", result))
      }
    }

  override fun definition() =
    ModuleDefinition {
      Name("BatiPlay")

      /** The account's one-time products, purchased or still pending (`pending` true: nothing is owned yet). */
      AsyncFunction("queryPurchases") Coroutine (::owned)

      /** The store's own name and formatted price for each one-time product it knows. */
      AsyncFunction("queryProductDetails") Coroutine { ids: List<String> -> describe(ids) }

      AsyncFunction("launchPurchase") Coroutine { id: String -> buy(id) }

      /** Play refunds a purchase nobody acknowledges within three days. */
      AsyncFunction("acknowledge") Coroutine { token: String ->
        check(
          connected().acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()),
          "acknowledge",
        )
        true
      }

      AsyncFunction("requestReview") Coroutine (::review)

      // The flow dies with its activity and no listener call follows: do not leave the caller waiting.
      OnActivityDestroys { slot.take()?.complete(false) }

      OnDestroy {
        slot.take()?.complete(false)
        client?.endConnection()
        client = null
      }
    }

  private suspend fun owned(): List<Map<String, Any>> {
    val found = connected().queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(INAPP).build())
    check(found.billingResult, "queryPurchases")
    return found.purchasesList
      .filter { it.purchaseState != Purchase.PurchaseState.UNSPECIFIED_STATE }
      .flatMap { p ->
        p.products.map { id ->
          mapOf(
            "productId" to id,
            "token" to p.purchaseToken,
            "acknowledged" to p.isAcknowledged,
            "pending" to (p.purchaseState == Purchase.PurchaseState.PENDING),
          )
        }
      }
  }

  private suspend fun describe(ids: List<String>): List<Map<String, String?>> =
    load(ids).map { d ->
      mapOf(
        "productId" to d.productId,
        "name" to d.name,
        "price" to d.oneTimePurchaseOfferDetails?.formattedPrice,
      )
    }

  private suspend fun buy(id: String): Boolean {
    val billing = connected()
    val product =
      details[id] ?: load(listOf(id)).firstOrNull() ?: throw unknownProduct(id)
    val activity = activity()
    val productParams =
      BillingFlowParams.ProductDetailsParams
        .newBuilder()
        .setProductDetails(product)
        .apply {
          // The offer whose price was shown, so what is charged is what was read.
          product.oneTimePurchaseOfferDetails?.offerToken?.let { setOfferToken(it) }
        }.build()
    val waiting = CompletableDeferred<Boolean>()
    slot.start(waiting)
    try {
      val flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams)).build()
      val started = withContext(Dispatchers.Main) { billing.launchBillingFlow(activity, flow) }
      if (started.responseCode != BillingClient.BillingResponseCode.OK) throw fail("launchPurchase", started)
      return withTimeoutOrNull(PURCHASE_TIMEOUT_MS) { waiting.await() } ?: false
    } finally {
      // Failure, cancellation or timeout: the slot must reopen.
      slot.release(waiting)
    }
  }

  private suspend fun review() = requestReview(activity())

  private fun activity() = appContext.currentActivity ?: throw CodedException("E_PLAY_NO_ACTIVITY", "no activity", null)

  private suspend fun load(ids: List<String>): List<ProductDetails> {
    val products =
      ids.map {
        QueryProductDetailsParams.Product
          .newBuilder()
          .setProductId(it)
          .setProductType(INAPP)
          .build()
      }
    val result =
      connected().queryProductDetails(QueryProductDetailsParams.newBuilder().setProductList(products).build())
    check(result.billingResult, "queryProductDetails")
    val found = result.productDetailsList.orEmpty()
    found.forEach { details[it.productId] = it }
    return found
  }

  /** A ready client, connecting (with a few retries, the Play Store app may still be waking) if needed. */
  private suspend fun connected(): BillingClient =
    mutex.withLock {
      client?.takeIf { it.isReady }?.let { return it }
      val context =
        appContext.reactContext?.applicationContext ?: throw CodedException("E_PLAY_NO_CONTEXT", "no context", null)
      var last: BillingResult? = null
      for (attempt in 1..ATTEMPTS) {
        // A fresh client per attempt: a failed one is ended, never started twice.
        val billing = newClient(context, listener)
        val result = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connect(billing) }
        if (result?.responseCode == BillingClient.BillingResponseCode.OK) {
          client?.endConnection()
          client = billing
          return billing
        }
        billing.endConnection()
        last = result
        // No Play Store, or a broken setup: waiting changes nothing. A timeout (null) may pass.
        if (attempt == ATTEMPTS || (result != null && result.responseCode !in RETRYABLE)) break
        delay(BACKOFF_MS * attempt)
      }
      throw fail("connect", last)
    }

  private companion object {
    const val INAPP = BillingClient.ProductType.INAPP
    const val ATTEMPTS = 3
    val RETRYABLE =
      setOf(
        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
        BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
        BillingClient.BillingResponseCode.SERVICE_TIMEOUT,
        BillingClient.BillingResponseCode.NETWORK_ERROR,
        BillingClient.BillingResponseCode.ERROR,
      )
    const val BACKOFF_MS = 500L
    const val CONNECT_TIMEOUT_MS = 10_000L
    const val PURCHASE_TIMEOUT_MS = 15 * 60_000L
  }
}

private fun unknownProduct(id: String) = CodedException("E_PLAY_UNKNOWN_PRODUCT", id, null)

internal fun check(
  result: BillingResult,
  call: String,
) {
  if (result.responseCode != BillingClient.BillingResponseCode.OK) throw fail(call, result)
}

/** The code carries the response code name (`E_PLAY_BILLING_ITEM_ALREADY_OWNED`), so JS can tell them apart. */
internal fun fail(
  call: String,
  result: BillingResult?,
) = CodedException(
  "E_PLAY_BILLING_${codeName(result?.responseCode)}",
  "$call: ${result?.responseCode} ${result?.debugMessage}",
  null,
)

private fun codeName(code: Int?): String =
  when (code) {
    BillingClient.BillingResponseCode.SERVICE_TIMEOUT -> "SERVICE_TIMEOUT"
    BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED -> "FEATURE_NOT_SUPPORTED"
    BillingClient.BillingResponseCode.SERVICE_DISCONNECTED -> "SERVICE_DISCONNECTED"
    BillingClient.BillingResponseCode.USER_CANCELED -> "USER_CANCELED"
    BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE -> "SERVICE_UNAVAILABLE"
    BillingClient.BillingResponseCode.BILLING_UNAVAILABLE -> "BILLING_UNAVAILABLE"
    BillingClient.BillingResponseCode.ITEM_UNAVAILABLE -> "ITEM_UNAVAILABLE"
    BillingClient.BillingResponseCode.DEVELOPER_ERROR -> "DEVELOPER_ERROR"
    BillingClient.BillingResponseCode.ERROR -> "ERROR"
    BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> "ITEM_ALREADY_OWNED"
    BillingClient.BillingResponseCode.ITEM_NOT_OWNED -> "ITEM_NOT_OWNED"
    BillingClient.BillingResponseCode.NETWORK_ERROR -> "NETWORK_ERROR"
    else -> "UNKNOWN"
  }

private fun newClient(
  context: android.content.Context,
  listener: PurchasesUpdatedListener,
): BillingClient =
  BillingClient
    .newBuilder(context)
    .setListener(listener)
    .enablePendingPurchases(
      PendingPurchasesParams
        .newBuilder()
        .enableOneTimeProducts()
        .build(),
    ).enableAutoServiceReconnection()
    .build()

private suspend fun connect(billing: BillingClient): BillingResult =
  suspendCancellableCoroutine { next ->
    val answered = AtomicBoolean(false)
    billing.startConnection(
      object : BillingClientStateListener {
        // Auto reconnection may call this again later: only the first answer is ours.
        override fun onBillingSetupFinished(result: BillingResult) {
          if (answered.compareAndSet(false, true)) next.resume(result)
        }

        // Auto reconnection handles a drop later; a connect that never finishes is the timeout's.
        override fun onBillingServiceDisconnected() = Unit
      },
    )
  }

/** The one purchase in flight; the caller and the billing listener thread both touch it. */
private class PurchaseSlot {
  private var current: CompletableDeferred<Boolean>? = null

  @Synchronized
  fun take(): CompletableDeferred<Boolean>? = current.also { current = null }

  @Synchronized
  fun start(waiting: CompletableDeferred<Boolean>) {
    if (current != null) throw CodedException("E_PLAY_PURCHASE_IN_FLIGHT", "a purchase is already open", null)
    current = waiting
  }

  @Synchronized
  fun release(waiting: CompletableDeferred<Boolean>) {
    if (current === waiting) current = null
  }
}
