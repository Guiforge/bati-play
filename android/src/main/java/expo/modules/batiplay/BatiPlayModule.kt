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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Google Play for Bati: Play Billing and Play In-App Review, behind five calls. The product ids
 * come from JavaScript, and so does every decision about what an entitlement unlocks: this module
 * only talks to the store. It is cloned into the app by the Play build and by nothing else.
 *
 * `launchPurchase` answers true when the purchase went through (or is pending), false when the
 * user backed out, and throws on any other failure. Every call throws when the store cannot be
 * reached, so the caller falls back to what it last knew.
 */
class BatiPlayModule : Module() {
  private val mutex = Mutex()
  private var client: BillingClient? = null
  private var purchase: CompletableDeferred<Boolean>? = null

  // The details the last query returned, by id: a purchase needs the object, not the id.
  private val details = mutableMapOf<String, ProductDetails>()

  private val listener =
    PurchasesUpdatedListener { result, _ ->
      when (result.responseCode) {
        BillingClient.BillingResponseCode.OK -> purchase?.complete(true)
        BillingClient.BillingResponseCode.USER_CANCELED -> purchase?.complete(false)
        else -> purchase?.completeExceptionally(fail("purchase", result))
      }
      purchase = null
    }

  override fun definition() =
    ModuleDefinition {
      Name("BatiPlay")

      /** What the account owns, subscriptions and one-time products, purchased and not pending. */
      AsyncFunction("queryPurchases") Coroutine (::owned)

      /** The store's own name and formatted price for each id it knows, whatever its type. */
      AsyncFunction("queryProductDetails") Coroutine { ids: List<String> -> describe(ids) }

      AsyncFunction("launchPurchase") Coroutine { id: String -> buy(id) }

      /** Play refunds a purchase nobody acknowledges within three days. */
      AsyncFunction("acknowledge") Coroutine { token: String -> acknowledge(token) }

      AsyncFunction("requestReview") Coroutine (::review)

      OnDestroy {
        client?.endConnection()
        client = null
      }
    }

  private suspend fun owned(): List<Map<String, Any>> =
    TYPES
      .flatMap { type ->
        val found = connected().queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build())
        check(found.billingResult, "queryPurchases")
        found.purchasesList
      }.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
      .flatMap { p ->
        p.products.map { id ->
          mapOf("productId" to id, "token" to p.purchaseToken, "acknowledged" to p.isAcknowledged)
        }
      }

  private suspend fun describe(ids: List<String>): List<Map<String, String?>> =
    load(ids).map { d ->
      val offer = d.subscriptionOfferDetails?.firstOrNull()
      mapOf(
        "productId" to d.productId,
        "type" to d.productType,
        "name" to d.name,
        "price" to (
          d.oneTimePurchaseOfferDetails?.formattedPrice
            ?: offer
              ?.pricingPhases
              ?.pricingPhaseList
              ?.lastOrNull()
              ?.formattedPrice
        ),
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
          // A subscription needs the offer it buys; the first one is the base plan.
          product.subscriptionOfferDetails?.firstOrNull()?.let { setOfferToken(it.offerToken) }
        }.build()
    val waiting = CompletableDeferred<Boolean>()
    purchase = waiting
    val flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams)).build()
    val started = billing.launchBillingFlow(activity, flow)
    if (started.responseCode != BillingClient.BillingResponseCode.OK) {
      purchase = null
      throw fail("launchPurchase", started)
    }
    return waiting.await()
  }

  private suspend fun acknowledge(token: String): Boolean {
    val result = connected().acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build())
    check(result, "acknowledge")
    return true
  }

  private suspend fun review() = requestReview(activity())

  private fun activity() = appContext.currentActivity ?: throw CodedException("E_PLAY_NO_ACTIVITY", "no activity", null)

  private suspend fun load(ids: List<String>): List<ProductDetails> {
    val billing = connected()
    val found =
      TYPES.flatMap { type ->
        val products =
          ids.map {
            QueryProductDetailsParams.Product
              .newBuilder()
              .setProductId(
                it,
              ).setProductType(type)
              .build()
          }
        val result =
          billing.queryProductDetails(
            QueryProductDetailsParams.newBuilder().setProductList(products).build(),
          )
        check(result.billingResult, "queryProductDetails")
        result.productDetailsList.orEmpty()
      }
    found.forEach { details[it.productId] = it }
    return found
  }

  /** A ready client, connecting (with a few retries, the Play Store app may still be waking) if needed. */
  private suspend fun connected(): BillingClient =
    mutex.withLock {
      client?.takeIf { it.isReady }?.let { return it }
      val context =
        appContext.reactContext?.applicationContext ?: throw CodedException("E_PLAY_NO_CONTEXT", "no context", null)
      val billing =
        BillingClient
          .newBuilder(context)
          .setListener(listener)
          .enablePendingPurchases(
            PendingPurchasesParams
              .newBuilder()
              .enableOneTimeProducts()
              .enablePrepaidPlans()
              .build(),
          ).enableAutoServiceReconnection()
          .build()
      var last: BillingResult? = null
      repeat(ATTEMPTS) { attempt ->
        val result = withTimeout(CONNECT_TIMEOUT_MS) { connect(billing) }
        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
          client = billing
          return billing
        }
        last = result
        delay(BACKOFF_MS * (attempt + 1))
      }
      billing.endConnection()
      throw fail("connect", last)
    }

  private suspend fun connect(billing: BillingClient): BillingResult =
    suspendCoroutine { next ->
      billing.startConnection(
        object : BillingClientStateListener {
          override fun onBillingSetupFinished(result: BillingResult) = next.resume(result)

          // Auto reconnection handles a drop later; a connect that never finishes is the timeout's.
          override fun onBillingServiceDisconnected() = Unit
        },
      )
    }

  private companion object {
    val TYPES = listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)
    const val ATTEMPTS = 3
    const val BACKOFF_MS = 500L
    const val CONNECT_TIMEOUT_MS = 10_000L
  }
}

private fun unknownProduct(id: String) = CodedException("E_PLAY_UNKNOWN_PRODUCT", id, null)

internal fun check(
  result: BillingResult,
  call: String,
) {
  if (result.responseCode != BillingClient.BillingResponseCode.OK) throw fail(call, result)
}

internal fun fail(
  call: String,
  result: BillingResult?,
) = CodedException("E_PLAY_BILLING", "$call: ${result?.responseCode} ${result?.debugMessage}", null)
