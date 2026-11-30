package com.mycelium.wapi.wallet.eth

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.mycelium.generated.wallet.database.WalletDB
import com.mycelium.net.HttpEndpoint
import com.mycelium.wapi.wallet.coins.Balance
import com.mycelium.wapi.wallet.eth.coins.EthTest
import com.mycelium.wapi.wallet.genericdb.EthAccountBacking
import com.mycelium.wapi.wallet.genericdb.accountBackingAdapter
import com.mycelium.wapi.wallet.genericdb.accountContextAdapter
import com.mycelium.wapi.wallet.genericdb.deprecatedAccountAdapter
import com.mycelium.wapi.wallet.genericdb.energyServiceFeeLinkAdapter
import com.mycelium.wapi.wallet.genericdb.erc20ContextAdapter
import com.mycelium.wapi.wallet.genericdb.ethAccountBackingAdapter
import com.mycelium.wapi.wallet.genericdb.ethContextAdapter
import com.mycelium.wapi.wallet.genericdb.feeEstimatorAdapter
import com.mycelium.wapi.wallet.genericdb.trc20ContextAdapter
import com.mycelium.wapi.wallet.genericdb.tronAccountBackingAdapter
import com.mycelium.wapi.wallet.genericdb.tronContextAdapter
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.crypto.Credentials
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.util.UUID

/**
 * Review fixes 2026-11-26: shared nonce floor across ETH and its tokens, pending token
 * transfers scoped to the token contract, and DROPPED only on a real "not found".
 */
class EthNonceAndPendingSafetyTest {

    // ------------------------------------------------------------------ pending token transfer

    private val owner = "0x1e05057855bb37ba4a057fa09bfe191066e15d2f"
    private val usdt = "0xdAC17F958D2ee523a2206206994597C13D831ec7"
    private val scamToken = "0x000000000000000000000000000000000000dead"
    private val mapper = ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    /** A pending `transfer(owner, 1e12)` sent by a stranger to [contract], without tokenTransfers. */
    private fun pendingTransferTo(contract: String): Tx {
        val data = "0xa9059cbb" + owner.removePrefix("0x").padStart(64, '0') +
                BigInteger.valueOf(1_000_000_000_000).toString(16).padStart(64, '0')
        val json = """{"txid":"0xabc","vin":[{"addresses":["0x9999999999999999999999999999999999999999"]}],
            |"vout":[{"addresses":["$contract"]}],"confirmations":0,
            |"ethereumSpecific":{"nonce":1,"gasLimit":60000,"gasPrice":1,"data":"$data"}}""".trimMargin()
        return mapper.readValue(json, Tx::class.java)
    }

    @Test
    fun `a transfer call on another contract is not booked to this token`() {
        assertNull(pendingTransferTo(scamToken).getPendingTokenTransfer(usdt, owner))
    }

    @Test
    fun `a transfer call on this token's contract is booked`() {
        val transfer = pendingTransferTo(usdt).getPendingTokenTransfer(usdt.lowercase(), owner)
        assertNotNull(transfer)
        assertEquals(BigInteger.valueOf(1_000_000_000_000), transfer!!.value)
    }

    // ------------------------------------------------------------------ not found vs network error

    private fun serviceAnswering(code: Int, body: String): Pair<EthBlockchainService, HttpServer> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return EthBlockchainService(listOf(HttpEndpoint("http://127.0.0.1:${server.address.port}"))) to server
    }

    @Test
    fun `blockbook 400 not found is TxNotFoundException`() {
        val (service, server) = serviceAnswering(400, """{"error":"Transaction '0x07' not found"}""")
        try {
            val e = runCatching { service.getTransaction("0x07") }.exceptionOrNull()
            assertTrue("got $e", e is TxNotFoundException)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a server error is an IOException but not TxNotFoundException`() {
        val (service, server) = serviceAnswering(502, "Bad Gateway")
        try {
            val e = runCatching { service.getTransaction("0x07") }.exceptionOrNull()
            assertTrue("got $e", e is IOException)
            assertFalse("got $e", e is TxNotFoundException)
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------------ nonce floor

    private fun account(nonce: Long): EthAccount {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        WalletDB.Schema.create(driver)
        val db = WalletDB(driver, accountBackingAdapter, accountContextAdapter,
            deprecatedAccountAdapter, energyServiceFeeLinkAdapter,
            erc20ContextAdapter, ethAccountBackingAdapter, ethContextAdapter,
            feeEstimatorAdapter,
            trc20ContextAdapter, tronAccountBackingAdapter, tronContextAdapter)
        val context = EthAccountContext(UUID.randomUUID(), EthTest, "eth", Balance.getZeroBalance(EthTest),
            {}, { null }, 0, nonce = BigInteger.valueOf(nonce))
        return EthAccount(11155111L, context,
            Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"),
            EthAccountBacking(db, UUID.randomUUID(), EthTest), null, EthBlockchainService(emptyList()))
    }

    @Test
    fun `a sync that lowers the stored nonce does not lower the next nonce`() {
        val acc = account(5)
        acc.bumpNonceAfterBroadcast(BigInteger.valueOf(7))  // e.g. a token send at 7 bumped the parent
        acc.setNonce(BigInteger.valueOf(5))                  // server hasn't indexed it yet
        assertEquals(BigInteger.valueOf(8), acc.nextNonce())
    }

    @Test
    fun `the floor never lowers a higher synced nonce`() {
        val acc = account(5)
        acc.recordBroadcastNonce(BigInteger.valueOf(6))
        acc.setNonce(BigInteger.valueOf(9))
        assertEquals(BigInteger.valueOf(9), acc.nextNonce())
    }

    @Test
    fun `without broadcasts the stored nonce is used`() {
        assertEquals(BigInteger.valueOf(5), account(5).nextNonce())
    }
}
