package com.mycelium.wapi.wallet.eth

import com.mycelium.net.HttpEndpoint
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 2026-11-30: blockbook answers 429 once more than ~10 requests are in flight on one
 * connection, and every ETH/ERC-20 account of a wallet syncs at once over the shared
 * HTTP/2 client. The service must cap its own concurrency, ride out 429s, and not fetch
 * the same address history once per account.
 */
class EthBlockbookRateLimitTest {
    private val owner = "0x1e05057855bb37ba4a057fa09bfe191066e15d2f"
    private var server: HttpServer? = null

    @After
    fun stop() {
        server?.stop(0)
    }

    private fun serve(handler: (HttpExchange) -> Pair<Int, String>): EthBlockchainService {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = Executors.newFixedThreadPool(32)
        s.createContext("/") { ex ->
            val (code, body) = handler(ex)
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        s.start()
        server = s
        return EthBlockchainService(listOf(HttpEndpoint("http://127.0.0.1:${s.address.port}")))
    }

    private fun tx(id: String, confirmations: Int) =
        """{"txid":"$id","confirmations":$confirmations,"vin":[],"vout":[]}"""

    private fun page(totalPages: Int, vararg txs: String) =
        """{"totalPages":$totalPages,"transactions":[${txs.joinToString(",")}]}"""

    @Test
    fun `a 429 is retried and the request then succeeds`() {
        val calls = AtomicInteger()
        val service = serve {
            if (calls.incrementAndGet() <= 2) 429 to """{"error":"rate limit exceeded"}"""
            else 200 to """{"blockbook":{"bestHeight":123}}"""
        }
        assertEquals(123, service.getBlockHeight().toInt())
        assertEquals(3, calls.get())
    }

    @Test
    fun `retries give up after the limit and surface the 429`() {
        val calls = AtomicInteger()
        val service = serve {
            calls.incrementAndGet()
            429 to """{"error":"rate limit exceeded"}"""
        }
        val e = runCatching { service.getTransaction("0x07") }.exceptionOrNull()
        assertTrue("got $e", e is IOException && e.message!!.contains("429"))
        assertEquals(1 + EthBlockchainService.MAX_RATE_LIMIT_RETRIES, calls.get())
    }

    @Test
    fun `no more than MAX_PARALLEL_REQUESTS are in flight at once`() {
        val inFlight = AtomicInteger()
        val peak = AtomicInteger()
        val service = serve {
            val now = inFlight.incrementAndGet()
            peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            Thread.sleep(50)
            inFlight.decrementAndGet()
            200 to """{"txid":"0x1","confirmations":1,"vin":[],"vout":[]}"""
        }
        val pool = Executors.newFixedThreadPool(30)
        (1..30).map { i -> pool.submit { service.getTransaction("0x$i") } }.forEach { it.get() }
        pool.shutdown()
        assertTrue("peak ${peak.get()}", peak.get() <= EthBlockchainService.MAX_PARALLEL_REQUESTS)
        assertTrue("peak ${peak.get()}", peak.get() > 1)
    }

    @Test
    fun `accounts sharing an address reuse one history fetch within a sync round`() {
        val historyCalls = AtomicInteger()
        val service = serve {
            historyCalls.incrementAndGet()
            200 to page(1, tx("0xa", 3), tx("0xb", 9))
        }
        val pool = Executors.newFixedThreadPool(8)
        (1..8).map {
            pool.submit<List<Tx>> {
                service.getTransactions(owner, knownConfirmedTxids = setOf("0xb"),
                    maxAgeMs = EthBlockchainService.SYNC_CACHE_MS)
            }
        }.forEach { assertEquals(2, it.get().size) }
        pool.shutdown()
        assertEquals(1, historyCalls.get())
    }

    @Test
    fun `a partial history does not satisfy a full sweep`() {
        val historyCalls = AtomicInteger()
        val service = serve { ex ->
            historyCalls.incrementAndGet()
            if (ex.requestURI.query.contains("page=2")) 200 to page(2, tx("0xc", 20))
            else 200 to page(2, tx("0xa", 3), tx("0xb", 9))
        }
        // incremental: stops on page 1 because 0xb is known
        assertEquals(2, service.getTransactions(owner, knownConfirmedTxids = setOf("0xb"),
            maxAgeMs = EthBlockchainService.SYNC_CACHE_MS).size)
        assertEquals(1, historyCalls.get())
        // a token account's first sync needs everything: must go to the server
        assertEquals(3, service.getTransactions(owner, maxAgeMs = EthBlockchainService.SYNC_CACHE_MS).size)
        assertEquals(3, historyCalls.get())
        // ...after which any incremental caller is served from the complete copy
        assertEquals(3, service.getTransactions(owner, knownConfirmedTxids = setOf("0xzz"),
            maxAgeMs = EthBlockchainService.SYNC_CACHE_MS).size)
        assertEquals(3, historyCalls.get())
    }

    @Test
    fun `send-time reads bypass the cache and a broadcast drops it`() {
        val historyCalls = AtomicInteger()
        val service = serve { ex ->
            if (ex.requestURI.path.contains("sendtx")) 200 to """{"result":"0xfeed"}"""
            else {
                historyCalls.incrementAndGet()
                200 to page(1, tx("0xa", 3))
            }
        }
        service.getTransactions(owner, maxAgeMs = EthBlockchainService.SYNC_CACHE_MS)
        service.getTransactions(owner)  // maxAgeMs = 0: fresh
        assertEquals(2, historyCalls.get())
        service.sendTransaction("0x00")
        service.getTransactions(owner, maxAgeMs = EthBlockchainService.SYNC_CACHE_MS)
        assertEquals(3, historyCalls.get())
    }

    @Test
    fun `backoff follows Retry-After and is capped`() {
        assertTrue(EthBlockchainService.rateLimitBackoffMs(0, "2") in 2000L..2250L)
        assertTrue(EthBlockchainService.rateLimitBackoffMs(0, null) in 500L..750L)
        assertTrue(EthBlockchainService.rateLimitBackoffMs(2, null) in 2000L..2250L)
        assertTrue(EthBlockchainService.rateLimitBackoffMs(0, "60") <= 5000L)
    }
}
