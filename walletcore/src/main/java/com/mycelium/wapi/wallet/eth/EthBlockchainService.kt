package com.mycelium.wapi.wallet.eth

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.mycelium.net.HttpEndpoint
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.io.InterruptedIOException
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random

/**
 * @param eip1559EstimatorUrl dedicated EIP-1559 gas estimator, injected by the app
 *        (BuildConfig.Eip1559Estimator) rather than compiled in — the URL that used
 *        to be hardcoded here pointed at a decommissioned host, and since every
 *        failure on this path is swallowed, the only symptom was that type-2
 *        signing silently never happened. Blank is fine: [EthFeeProvider] then
 *        derives the snapshot from the base fee instead.
 */
open class EthBlockchainService @JvmOverloads constructor(
    private var endpoints: List<HttpEndpoint>,
    private val eip1559EstimatorUrl: String = "",
) : ServerEthListChangedListener {
    private val mapper = ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    // Last successful EIP-1559 fee snapshot. Populated by EthFeeProvider's
    // refresh and read non-blocking at tx-build time to recover the tip that
    // matches a chosen maxFeePerGas cap (the fee picker only carries the cap).
    @Volatile
    private var lastEip1559: Eip1559Snapshot? = null

    // One shared connection pool/dispatcher for every call. A new OkHttpClient per request
    // kept its own pool alive for 5 min, so each sync (up to ~20 getTransaction calls per
    // account, triggered on every resume) leaked hundreds of TLS sessions until OOM.
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val streamingClient = httpClient.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    // No silent retries for broadcasts: OkHttp would otherwise re-POST after a lost response and
    // surface only the retry's error (e.g. UnknownHostException once the network is gone), which
    // broadcastSignedEthTx would take as "provably not sent" although the first POST reached the node.
    private val sendClient = streamingClient.newBuilder()
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    // Blockbook limits concurrent requests per connection (measured 2026-11-30 on
    // blockbook2:9116 over HTTP/2: 8 in flight on one connection pass, 20 in flight
    // get ~40% 429 "rate limit exceeded", 80 in flight ~80%). The shared client above
    // multiplexes every account's sync over that one h2 connection, so a wallet with
    // dozens of ETH/ERC-20 accounts fired 100+ concurrent requests at startup and most
    // accounts failed their sync. Keep the in-flight count well under the limit.
    // OkHttp's Dispatcher.maxRequestsPerHost doesn't help: it only governs enqueue(),
    // and everything here is a blocking execute().
    private val requestGate = Semaphore(MAX_PARALLEL_REQUESTS, true)

    /**
     * Runs [request] holding a [requestGate] permit for the whole exchange (body read
     * included), retrying with backoff while the server answers 429. A 429 comes from the
     * rate limiter before the request reaches the node, so retrying is safe even for
     * POST /sendtx. [handle] gets the final response; it is closed afterwards.
     */
    private fun <T> execute(client: OkHttpClient, request: Request, handle: (okhttp3.Response) -> T): T {
        var attempt = 0
        while (true) {
            val delayMs: Long
            try {
                requestGate.acquire()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted waiting for a blockbook slot")
            }
            try {
                val response = client.newCall(request).execute()
                if (response.code != HTTP_TOO_MANY_REQUESTS || attempt >= MAX_RATE_LIMIT_RETRIES) {
                    return response.use(handle)
                }
                delayMs = rateLimitBackoffMs(attempt, response.header("Retry-After"))
                response.close()
            } finally {
                requestGate.release()
            }
            attempt++
            logger.log(Level.INFO, "Blockbook 429 for ${request.url.encodedPath}, retry $attempt in $delayMs ms")
            try {
                Thread.sleep(delayMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted during 429 backoff")
            }
        }
    }

    private fun client(urlString: String): String {
        val request = Request.Builder().url(urlString).build()
        return execute(httpClient, request) { response ->
            if (!response.isSuccessful) throw IOException("Unexpected code $response")
            response.body?.string() ?: throw IOException("Empty body")
        }
    }

    // Stream-parse to avoid OOM on accounts with large tx histories (loading
    // the full body as a String can require 100+ MB before parsing starts).
    private fun <T> streamedRequest(urlString: String, type: Class<T>): T {
        val request = Request.Builder().url(urlString).build()
        return execute(streamingClient, request) { response ->
            if (!response.isSuccessful) {
                // Blockbook answers an unknown txid with 400 {"error":"Transaction '0x…' not found"}.
                // Tell that apart from transport/server failures: only the former means the
                // node really doesn't have the tx.
                val notFound = response.code == 400 &&
                        (runCatching { response.peekBody(4096).string() }.getOrNull()
                            ?.contains("not found", ignoreCase = true) == true)
                if (notFound) throw TxNotFoundException("Not found: $urlString")
                throw IOException("Unexpected code $response")
            }
            val body = response.body ?: throw IOException("Empty body")
            mapper.readValue(body.byteStream(), type)
        }
    }

    // ---- Short-lived, process-wide dedupe of per-address reads ----------------------------
    //
    // An ETH account and each of its ERC-20 token accounts share one address, and every one
    // of them fetched the full address history (blockbook's `&contract=` filter is broken, see
    // fetchTransactions) plus the txids list on each sync — the same pages 2-4 times in one
    // round. One service instance serves all those accounts, so the first fetch per address is
    // kept for [SYNC_CACHE_MS] and the rest reuse it. Concurrent callers for the same address
    // wait on a per-address lock instead of all going to the server at once.
    // Only sync paths opt in (maxAgeMs > 0); send-time reads (nonce, stuck-queue) stay fresh,
    // and a broadcast drops everything cached.

    private class HistoryEntry(val txs: List<Tx>, val complete: Boolean, val fetchedAt: Long)
    private class TxidsEntry(val txids: List<String>, val fetchedAt: Long)

    private val historyCache = ConcurrentHashMap<String, HistoryEntry>()
    private val txidsCache = ConcurrentHashMap<String, TxidsEntry>()
    private val addressLocks = ConcurrentHashMap<String, Any>()

    @Volatile
    private var blockHeightCache: Pair<BigInteger, Long>? = null

    private fun lockFor(key: String): Any = addressLocks.getOrPut(key) { Any() }

    private fun now() = System.currentTimeMillis()

    /** Drop all cached reads, e.g. after a broadcast changed what the server will report. */
    fun invalidateCaches() {
        historyCache.clear()
        txidsCache.clear()
        blockHeightCache = null
    }

    /**
     * A cached history can answer a request when it is the full history, or when it already
     * reaches a confirmed tx the caller stores — blockbook is newest-first, so everything
     * older than that is known to the caller. This is the same stop rule fetchTransactions
     * paginates by, just applied to someone else's fetch.
     */
    private fun HistoryEntry.covers(knownConfirmedTxids: Set<String>): Boolean =
        complete || (knownConfirmedTxids.isNotEmpty() &&
                txs.any { it.confirmations.signum() > 0 && it.txid in knownConfirmedTxids })

    @Throws(IOException::class)
    private fun fetchTransactions(
        address: String,
        knownConfirmedTxids: Set<String>,
        maxAgeMs: Long,
    ): List<Tx> {
        val key = address.lowercase()
        synchronized(lockFor(key)) {
            if (maxAgeMs > 0) {
                historyCache[key]
                    ?.takeIf { now() - it.fetchedAt <= maxAgeMs && it.covers(knownConfirmedTxids) }
                    ?.let { return it.txs }
            }
            val fetchedAt = now()
            val (txs, complete) = fetchTransactionsFromServer(address, knownConfirmedTxids)
            // Never replace a complete history with a partial one from the same moment.
            val previous = historyCache[key]
            if (complete || previous == null || !previous.complete || fetchedAt - previous.fetchedAt > SYNC_CACHE_MS) {
                historyCache[key] = HistoryEntry(txs, complete, fetchedAt)
            }
            return txs
        }
    }

    /** @return the transactions fetched and whether that was the whole history. */
    @Throws(IOException::class)
    private fun fetchTransactionsFromServer(
        address: String,
        knownConfirmedTxids: Set<String>,
    ): Pair<List<Tx>, Boolean> {
        // Blockbook has a bug with `&contract=...` filtering — server returns 0 txs/balance.
        // Fetch all address txs and rely on client-side filtering in getTransactions().
        // Small page size keeps each response bounded — on busy addresses a
        // page=200 response can be megabytes of JSON, and parsing it on the
        // single-threaded JSON path dominates the incremental-sync wall clock.
        // 50 matches getAddressTxids and is comfortably larger than the rate
        // at which new txs land between syncs, so incremental sweeps still
        // stop after the first page in the common case.
        val pageSize = 50
        var urlString = "${endpoints.random()}/api/v2/address/$address?details=txs&pageSize=$pageSize"

        val result: MutableList<Tx> = mutableListOf()

        val initialResponse = streamedRequest(urlString, Response::class.java)
        result.addAll(initialResponse.transactions)
        // Incremental sync: blockbook orders newest-first. As soon as a page
        // contains a confirmed tx the caller already has locally, we know
        // everything older is already stored too — stop paginating. Pending
        // txs (confirmations == 0) don't trigger the stop: they can move
        // between pages and must always be (re-)observed at the top.
        // Callers pass an empty set to force a full sweep (initial sync).
        if (initialResponse.totalPages > 1 && knownConfirmedTxids.isNotEmpty()
            && initialResponse.transactions.any { it.confirmations.signum() > 0 && it.txid in knownConfirmedTxids }) {
            return result to false
        }
        for (i in 2..initialResponse.totalPages) {
            urlString = "${endpoints.random()}/api/v2/address/$address?details=txs&pageSize=$pageSize&page=$i"
            val response = streamedRequest(urlString, Response::class.java)
            result.addAll(response.transactions)
            if (i < initialResponse.totalPages && knownConfirmedTxids.isNotEmpty()
                && response.transactions.any { it.confirmations.signum() > 0 && it.txid in knownConfirmedTxids }) {
                return result to false
            }
        }
        return result to true
    }

    // open: unit tests fake the node to drop a response after sending
    open fun sendTransaction(hex: String): SendResult {
        val request = Request.Builder()
                .url("${endpoints.random()}/api/v2/sendtx/")
                .post(RequestBody.create(null, hex))
                .build()
        try {
            val result = execute(sendClient, request) { response ->
                mapper.readValue(response.body!!.string(), SendTxResponse::class.java)
            }
            return SendResult(result.result != null, result.error)
        } finally {
            // Whatever the outcome, the address views may change now — don't let a sync
            // within the next few seconds serve a pre-broadcast history or txids list.
            invalidateCaches()
        }
    }

    /**
     * Every ETH and ERC-20 account asks for the height at the start of its sync; within one
     * round they all get the same answer, so serve it from a [BLOCK_HEIGHT_CACHE_MS] cache.
     */
    fun getBlockHeight(): BigInteger {
        blockHeightCache?.let { (height, at) -> if (now() - at <= BLOCK_HEIGHT_CACHE_MS) return height }
        synchronized(lockFor(BLOCK_HEIGHT_LOCK_KEY)) {
            blockHeightCache?.let { (height, at) -> if (now() - at <= BLOCK_HEIGHT_CACHE_MS) return height }
            // /api/v2 (not /api/) — returns the same {"blockbook":{"bestHeight":...}}
            // payload, but the bare /api/ path is blocked by Cloudflare on the
            // public Trezor blockbook instances.
            val urlString = "${endpoints.random()}/api/v2"
            val height = mapper.readValue(client(urlString), ApiResponse::class.java).blockbook!!.bestHeight
            blockHeightCache = height to now()
            return height
        }
    }

    fun getNonce(address: String): BigInteger {
        val urlString = "${endpoints.random()}/api/v2/address/$address?details=basic"
        // Go through streamedRequest() so the OkHttp connect/read timeouts
        // apply. mapper.readValue(URL(...)) uses java.net.HttpURLConnection
        // with a default timeout of 0 (infinite) and can hang sync forever.
        val result = streamedRequest(urlString, AccountBasicInfoResponse::class.java)
        // Blockbook's `nonce` is the next nonce to use; `unconfirmedTxs` counts
        // ALL unconfirmed txs at the address (including incoming), so adding it
        // over-counts and produces gaps that leave sent txs stuck in the mempool.
        return result.nonce
    }

    fun getBalance(address: String): BalanceResponse {
        val urlString = "${endpoints.random()}/api/v2/address/$address?details=basic"
        val result = streamedRequest(urlString, AccountBasicInfoResponse::class.java)
        return BalanceResponse(result.balance, result.unconfirmedBalance)
    }

    /**
     * `eth_estimateGas` through Blockbook: its REST estimatefee ignores tx parameters, but the
     * WebSocket `estimateFee` with a `specific` tx runs the node's estimateGas and returns it as
     * `feeLimit` (same server as everything else — no third-party RPC, no address leak).
     * Verified 2026-11-26 on the mainnet Blockbook: EOA 21000, EIP-7702 delegated EOA 21220,
     * WETH 45110, a reverting contract `{"error":{"message":"execution reverted"}}`.
     *
     * Blocking; must not run on the main thread.
     * @throws IOException transport errors and node errors other than a revert
     */
    @Throws(IOException::class)
    open fun estimateGas(from: String, to: String, value: BigInteger, data: String?): GasEstimateResult {
        val wsUrl = endpoints.random().toString().trimEnd('/') + "/websocket"
        val specific = linkedMapOf("from" to from, "to" to to, "value" to "0x" + value.toString(16))
        data?.takeIf { it.isNotBlank() }?.let { specific["data"] = if (it.startsWith("0x")) it else "0x$it" }
        val payload = mapper.writeValueAsString(mapOf("id" to "1", "method" to "estimateFee",
                "params" to mapOf("blocks" to listOf(2), "specific" to specific)))
        val answer = AtomicReference<String?>()
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val socket = httpClient.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                webSocket.send(payload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                answer.set(text)
                done.countDown()
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                failure.set(t)
                done.countDown()
            }
        })
        if (!done.await(ESTIMATE_GAS_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            socket.cancel()
            throw IOException("estimateFee timed out")
        }
        answer.get()?.let { text ->
            val data = mapper.readTree(text).path("data")
            val error = data.path("error")
            if (!error.isMissingNode) {
                val message = error.path("message").asText("")
                if (message.contains("revert", ignoreCase = true)) return GasEstimateResult.Reverted(message)
                throw IOException("estimateFee: $message")
            }
            val limit = data.path(0).path("feeLimit").asText("").toBigIntegerOrNull()
                    ?: throw IOException("estimateFee: no feeLimit")
            return GasEstimateResult.Ok(limit)
        }
        val t = failure.get()
        throw t as? IOException ?: IOException(t)
    }

    open fun getTransaction(hash: String): Tx {
        val urlString = "${endpoints.random()}/api/v2/tx/$hash"

        return streamedRequest(urlString, Tx::class.java)
    }

    /**
     * @param maxAgeMs accept a history fetched for this address by another account up to this
     *        long ago (see the cache notes above). 0 = always ask the server; sync paths pass
     *        [SYNC_CACHE_MS].
     */
    @JvmOverloads
    fun getTransactions(
        address: String,
        contractAddress: String? = null,
        knownConfirmedTxids: Set<String> = emptySet(),
        maxAgeMs: Long = 0,
    ): List<Tx> {
        val txs = fetchTransactions(address, knownConfirmedTxids, maxAgeMs)
        return if (contractAddress != null) {
            txs.filter { tx -> tx.getTokenTransfer(contractAddress, address) != null }
        } else {
            txs
        }
    }

    // Blockbook's /api/v2/address/{addr}?details=txs list silently drops
    // pending txs. The default (no `details`) endpoint returns a `txids` array
    // that does include recent pending ones at the top. Use this to discover
    // hashes we then fetch individually via getTransaction().
    @JvmOverloads
    @Throws(IOException::class)
    fun getAddressTxids(address: String, maxAgeMs: Long = 0): List<String> {
        val key = address.lowercase()
        synchronized(lockFor("txids:$key")) {
            if (maxAgeMs > 0) {
                txidsCache[key]?.takeIf { now() - it.fetchedAt <= maxAgeMs }?.let { return it.txids }
            }
            val fetchedAt = now()
            val url = "${endpoints.random()}/api/v2/address/$address?details=txids&pageSize=50"
            val txids = streamedRequest(url, AddressTxidsResponse::class.java).txids
            txidsCache[key] = TxidsEntry(txids, fetchedAt)
            return txids
        }
    }

    fun feeEstimation(block: Int): FeeResult {
        val urlString = "${endpoints.random()}/api/v2/estimatefee/$block"
        return streamedRequest(urlString, FeeResult::class.java)
    }

    /**
     * EIP-1559 fee estimate from the dedicated estimator service (base fee +
     * per-tier cap and tip). Pure fetch — the caller decides whether to cache
     * it via [cacheEip1559Fees]. Throws on network/parse failure so the caller
     * can fall back to the legacy per-block path.
     */
    @Throws(IOException::class)
    fun eip1559FeeEstimation(): Eip1559Snapshot {
        if (eip1559EstimatorUrl.isBlank()) throw IOException("No EIP-1559 estimator configured")
        return streamedRequest(eip1559EstimatorUrl, Eip1559Response::class.java).toSnapshot()
    }

    /** Last cached EIP-1559 snapshot, or null if none/cleared. Non-blocking. */
    fun lastEip1559Fees(): Eip1559Snapshot? = lastEip1559

    fun cacheEip1559Fees(snapshot: Eip1559Snapshot) {
        lastEip1559 = snapshot
    }

    /** Drop the cached snapshot so tip recovery falls back to legacy signing. */
    fun clearEip1559Fees() {
        lastEip1559 = null
    }

    /**
     * Recover the priority fee (tip) matching a chosen maxFeePerGas cap from the
     * last cached snapshot. Picks the tier whose cap is nearest the chosen value
     * (exact for the standard tiers), clamped so the tip is at least 1 wei and
     * never exceeds the available headroom (cap - baseFee). Returns null when no
     * snapshot is cached or the cap leaves no room above the base fee — the
     * caller should then sign legacy.
     */
    fun priorityFeeFor(maxFeePerGas: BigInteger): BigInteger? {
        val snapshot = lastEip1559 ?: return null
        val tier = snapshot.tiers.minByOrNull { (it.maxFeePerGas - maxFeePerGas).abs() } ?: return null
        val headroom = maxFeePerGas - snapshot.baseFeePerGas
        if (headroom < BigInteger.ONE) return null
        return tier.maxPriorityFeePerGas.max(BigInteger.ONE).min(headroom)
    }

    override fun serverListChanged(newEndpoints: Array<HttpEndpoint>) {
        endpoints = newEndpoints.toList()
        invalidateCaches()
    }
    class SendResult(val success: Boolean, val message: String?)

    companion object {
        private val logger: Logger = Logger.getLogger(EthBlockchainService::class.java.simpleName)

        /** Requests in flight to blockbook at once; the server starts 429-ing at ~10-12 per connection. */
        const val MAX_PARALLEL_REQUESTS = 6
        const val MAX_RATE_LIMIT_RETRIES = 3
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val MAX_BACKOFF_MS = 5_000L

        /** How long a per-address history / txids read is shared between the accounts of one sync round. */
        const val SYNC_CACHE_MS = 15_000L
        private const val BLOCK_HEIGHT_CACHE_MS = 5_000L
        private const val BLOCK_HEIGHT_LOCK_KEY = "blockHeight"

        /** 500 ms, 1 s, 2 s (+ jitter), or the server's Retry-After when it sends one; capped. */
        internal fun rateLimitBackoffMs(attempt: Int, retryAfter: String?): Long {
            val fromServer = retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.times(1000)
            val base = fromServer ?: (500L shl attempt.coerceAtMost(4))
            return (base + Random.nextLong(0, 250)).coerceAtMost(MAX_BACKOFF_MS)
        }
    }
}

data class BalanceResponse(val confirmed: BigInteger, val unconfirmed: BigInteger)

private class ApiResponse {
    val blockbook: BlockbookInfo? = null
}

private class AccountBasicInfoResponse {
    val nonce: BigInteger = BigInteger.ZERO
    val unconfirmedTxs: Long = 0
    val balance: BigInteger = BigInteger.ZERO
    val unconfirmedBalance: BigInteger = BigInteger.ZERO
}

private class BlockbookInfo {
    val bestHeight: BigInteger = BigInteger.ZERO
}

private class SendTxResponse {
    val result: String? = null
    val error: String? = null
}

private class Response {
    var transactions: List<Tx> = emptyList()
    val totalPages: Int = 0
}

private class AddressTxidsResponse {
    val txids: List<String> = emptyList()
}

sealed class GasEstimateResult {
    data class Ok(val gas: BigInteger) : GasEstimateResult()

    /** The node simulated the tx and it reverts: sending it would only burn the fee. */
    data class Reverted(val message: String) : GasEstimateResult()
}

private const val ESTIMATE_GAS_TIMEOUT_SEC = 15L

/** The server answered that it does not know the requested transaction (not a transport error). */
class TxNotFoundException(message: String) : IOException(message)

class Tx {
    val txid: String = ""

    @JsonProperty("vin")
    private val vin: List<Vin> = emptyList()

    @JsonProperty("vout")
    private val vout: List<Vin> = emptyList()

    val from: String
        get() = vin[0].addresses!![0]

    val to: String?
        get() = vout[0].addresses?.get(0)

    val blockHeight: BigInteger = BigInteger.ZERO
    val confirmations: BigInteger = BigInteger.ZERO
    val blockTime: Long = 0
    val value: BigInteger = BigInteger.ZERO
    val fees: BigInteger = BigInteger.ZERO
    // the ether that was sent to the user by a contract
    var internalValue: BigInteger? = BigInteger.ZERO

    @JsonProperty("ethereumSpecific")
    private val ethereumSpecific: EthereumSpecific? = null

    val nonce: BigInteger
        get() = ethereumSpecific!!.nonce

    val gasLimit: BigInteger
        get() = ethereumSpecific!!.gasLimit

    val gasUsed: BigInteger?
        get() = ethereumSpecific!!.gasUsed

    /**
     * For a pending type-2 tx blockbook reports the effective price (base fee + tip) as `gasPrice`,
     * which is below the tx's cap: a replacement bumped off it is rejected ("could not replace
     * existing tx"). Until the tx mines, use the cap; once mined the effective price is what was paid.
     */
    val gasPrice: BigInteger
        get() = ethereumSpecific!!.let {
            if (confirmations.signum() == 0 && it.maxFeePerGas.signum() > 0) it.maxFeePerGas else it.gasPrice
        }

    val success: Boolean
        get() = ethereumSpecific!!.status

    /** Why the transaction failed, when the server tells us. Null for successful txs. */
    val failureReason: String?
        get() = ethereumSpecific?.error?.takeIf { it.isNotBlank() }
    val tokenTransfers: List<TokenTransfer> = emptyList()

    fun getTokenTransfer(contractAddress: String, ownerAddress: String): TokenTransfer? {
        val ours = tokenTransfers.filter {
            it.token().equals(contractAddress, true) &&
                    (it.to.equals(ownerAddress, true) || it.from.equals(ownerAddress, true))
        }
        if (ours.isEmpty()) return null
        // Net the transfers rather than adding them up. One transaction can both
        // credit and debit the same token for the same address — a swap, a partial
        // refund, a router hop — and summing them reported the two legs as one
        // oversized transfer in whichever direction the first entry happened to
        // take, which then landed in the balance.
        val net = ours.fold(BigInteger.ZERO) { acc, t ->
            when {
                t.to.equals(ownerAddress, true) && !t.from.equals(ownerAddress, true) -> acc + t.value
                t.from.equals(ownerAddress, true) && !t.to.equals(ownerAddress, true) -> acc - t.value
                else -> acc // self-transfer: no net movement
            }
        }
        val template = ours.first()
        // Direction follows the net amount, not whichever leg happened to be
        // first, and the counterparty is taken from a leg that actually has one —
        // falling back to the owner would make a net-outgoing transfer look like a
        // self-transfer and drop it from the balance entirely.
        return if (net.signum() >= 0) {
            val sender = ours.firstOrNull { !it.from.equals(ownerAddress, true) }?.from ?: ownerAddress
            TokenTransfer(sender, ownerAddress, template.contract, template.token, template.name, net)
        } else {
            val recipient = ours.firstOrNull { !it.to.equals(ownerAddress, true) }?.to ?: ownerAddress
            TokenTransfer(ownerAddress, recipient, template.contract, template.token, template.name, net.negate())
        }
    }

    // For pending txs where tokenTransfers is empty, decode ERC20
    // transfer(address,uint256) from ethereumSpecific.data.
    // Selector 0xa9059cbb = transfer(address,uint256)
    fun getPendingTokenTransfer(contractAddress: String, ownerAddress: String): TokenTransfer? {
        if (tokenTransfers.isNotEmpty()) return getTokenTransfer(contractAddress, ownerAddress)
        // The tx must call THIS token's contract. Without the check any
        // `transfer(victim, x)` on any contract — e.g. a scam token — was booked
        // as a pending USDT/USDC/... transfer and later settled as a confirmed
        // phantom balance. Verified 2026-11-26 on the mainnet Blockbook: for
        // pending ERC20 txs vout[0] is the contract (and tokenTransfers is
        // usually already filled, so this fallback is rarely reached).
        if (!to.equals(contractAddress, ignoreCase = true)) return null
        val data = ethereumSpecific?.data ?: return null
        val hex = data.removePrefix("0x")
        if (hex.length < 136) return null
        val selector = hex.substring(0, 8)
        if (!selector.equals("a9059cbb", true)) return null
        val recipientAddress = "0x" + hex.substring(32, 72)
        val amount = BigInteger(hex.substring(72, 136), 16)
        if (!from.equals(ownerAddress, true) && !recipientAddress.equals(ownerAddress, true)) return null
        return TokenTransfer(from, recipientAddress, contractAddress, "", "", amount)
    }

    override fun toString(): String {
        return """{'txid':$txid,'from':$from,'to':$to,'blockHeight':$blockHeight,'confirmations':$confirmations,
            |'blockTime':$blockTime,'value':$value,'fees':$fees,'nonce':$nonce,'gasLimit':$gasLimit,
            |'gasUsed':$gasUsed,'gasPrice':$gasPrice,${tokenTransfers}}
        """.trimMargin()
    }
}

private class Vin {
    val addresses: List<String>? = emptyList()
}

class TokenTransfer(
    val from: String = "",
    val to: String = "",
    val contract: String = "",
    val token: String = "",
    val name: String = "",
    val value: BigInteger = BigInteger.ZERO
) {

    fun token() = contract.ifEmpty { token }

    override fun toString() = "{'from':$from,'to':$to,'token':${token()},'name':$name,'value':$value}"
}

data class FeeResult(
    val result: BigDecimal = BigDecimal.ZERO
)

// The four fee tiers shown in the UI, mapped to our FeeEstimationsGeneric.
enum class EthFeeLevel { LOW, ECONOMY, NORMAL, HIGH }

/** One tier of an EIP-1559 estimate: the cap and the tip (all in wei). */
data class Eip1559Tier(
    val level: EthFeeLevel,
    val maxFeePerGas: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
)

/** Parsed EIP-1559 estimate: the current base fee plus the per-tier caps/tips. */
data class Eip1559Snapshot(
    val baseFeePerGas: BigInteger,
    val tiers: List<Eip1559Tier>,
) {
    fun tier(level: EthFeeLevel): Eip1559Tier? = tiers.firstOrNull { it.level == level }
}

private val ESTIMATOR_SPEED_TO_LEVEL = mapOf(
    "safe_low" to EthFeeLevel.LOW,
    "average" to EthFeeLevel.ECONOMY,
    "fast" to EthFeeLevel.NORMAL,
    "fastest" to EthFeeLevel.HIGH,
)

private class Eip1559Response {
    @JsonProperty("base_fee_per_gas")
    var baseFeePerGas: BigInteger = BigInteger.ZERO

    @JsonProperty("price_levels")
    var priceLevels: List<Level> = emptyList()

    class Level {
        var speed: String = ""

        @JsonProperty("max_fee_per_gas")
        var maxFeePerGas: BigInteger = BigInteger.ZERO

        @JsonProperty("max_priority_fee_per_gas")
        var maxPriorityFeePerGas: BigInteger = BigInteger.ZERO
    }

    fun toSnapshot(): Eip1559Snapshot {
        val tiers = priceLevels.mapNotNull { level ->
            ESTIMATOR_SPEED_TO_LEVEL[level.speed]?.let {
                Eip1559Tier(it, level.maxFeePerGas, level.maxPriorityFeePerGas)
            }
        }
        return Eip1559Snapshot(baseFeePerGas, tiers)
    }
}

private class EthereumSpecific {
    val nonce: BigInteger = BigInteger.ZERO
    val gasLimit: BigInteger = BigInteger.ZERO
    val gasUsed: BigInteger = BigInteger.ZERO
    val gasPrice: BigInteger = BigInteger.ZERO
    val maxFeePerGas: BigInteger = BigInteger.ZERO
    val data: String? = null
    val status: Boolean = true

    /** Revert reason blockbook reports for a failed tx, e.g. "Out of gas." */
    val error: String? = null
}

interface ServerEthListChangedListener {
    fun serverListChanged(newEndpoints: Array<HttpEndpoint>)
}
