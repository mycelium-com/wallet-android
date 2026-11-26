package com.mycelium.wapi.wallet.eth

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.mycelium.generated.wallet.database.WalletDB
import com.mycelium.wapi.wallet.btc.FeePerKbFee
import com.mycelium.wapi.wallet.coins.Balance
import com.mycelium.wapi.wallet.coins.Value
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.web3j.crypto.Credentials
import java.io.IOException
import java.math.BigInteger
import java.util.UUID

/**
 * Plain ETH sends used a fixed 21000, which reverts out of gas (fee burned) when the recipient is
 * a contract or an EIP-7702 delegated EOA. The limit now comes from the node's estimate.
 */
class EthGasEstimateTest {
    private val delegated = "0x1014ebbad445f4cbafc655d4888bc8411c155305"
    private val contract = "0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2"
    private val reverting = "0x00Fe78205F5F0E63B8aD2b2AE5337f538a610E04"
    private val eoa = "0x1e05057855bb37ba4a057fa09bfe191066e15d2e"

    /** Answers like the mainnet Blockbook did on 2026-11-26. */
    private class FakeNode : EthBlockchainService(emptyList()) {
        var calls = 0
        var offline = false
        override fun estimateGas(from: String, to: String, value: BigInteger, data: String?): GasEstimateResult {
            calls++
            if (offline) throw IOException("no route")
            return when (to.lowercase()) {
                "0x1014ebbad445f4cbafc655d4888bc8411c155305" -> GasEstimateResult.Ok(BigInteger.valueOf(21_220))
                "0xc02aaa39b223fe8d0a0e5c4f27ead9083c756cc2" -> GasEstimateResult.Ok(BigInteger.valueOf(45_110))
                "0x00fe78205f5f0e63b8ad2b2ae5337f538a610e04" -> GasEstimateResult.Reverted("execution reverted")
                else -> GasEstimateResult.Ok(BigInteger.valueOf(21_000))
            }
        }
    }

    private fun account(node: EthBlockchainService): EthAccount {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        WalletDB.Schema.create(driver)
        val db = WalletDB(driver, accountBackingAdapter, accountContextAdapter,
            deprecatedAccountAdapter, energyServiceFeeLinkAdapter,
            erc20ContextAdapter, ethAccountBackingAdapter, ethContextAdapter,
            feeEstimatorAdapter,
            trc20ContextAdapter, tronAccountBackingAdapter, tronContextAdapter)
        val oneEth = Value.valueOf(EthTest, BigInteger.TEN.pow(18))
        val context = EthAccountContext(UUID.randomUUID(), EthTest, "eth",
            Balance(oneEth, Value.zeroValue(EthTest), Value.zeroValue(EthTest), Value.zeroValue(EthTest)),
            {}, { null }, 0, nonce = BigInteger.ZERO)
        return EthAccount(11155111L, context,
            Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"),
            EthAccountBacking(db, UUID.randomUUID(), EthTest), null, node)
    }

    private fun limit(e: GasLimitEstimate?) = (e as GasLimitEstimate.Limit).gasLimit.toLong()

    @Test
    fun `a codeless recipient keeps the exact 21000`() {
        assertEquals(21_000L, limit(account(FakeNode()).estimateGasLimit(eoa, null)))
    }

    @Test
    fun `a delegated EOA and a contract get the estimate plus 25 percent`() {
        val acc = account(FakeNode())
        assertEquals(26_525L, limit(acc.estimateGasLimit(delegated, null)))
        assertEquals(56_387L, limit(acc.estimateGasLimit(contract, null)))
    }

    @Test
    fun `a reverting recipient is reported and not cached as a limit`() {
        val acc = account(FakeNode())
        assertSame(GasLimitEstimate.WillRevert, acc.estimateGasLimit(reverting, null))
        assertNull(acc.cachedGasLimit(reverting, null))
    }

    @Test
    fun `an unreachable node gives no estimate and createTx keeps the default`() {
        val node = FakeNode().apply { offline = true }
        val acc = account(node)
        assertNull(acc.estimateGasLimit(contract, null))
        val tx = acc.createTx(EthAddress(EthTest, contract), Value.valueOf(EthTest, BigInteger.ONE),
            FeePerKbFee(Value.valueOf(EthTest, BigInteger.valueOf(1_000_000_000))), null) as EthTransaction
        assertEquals(BigInteger.valueOf(21_000), tx.gasLimit)
    }

    @Test
    fun `createTx and MAX use the cached estimate, a custom limit wins`() {
        val acc = account(FakeNode())
        acc.estimateGasLimit(contract, null)
        val to = EthAddress(EthTest, contract)
        val fee = FeePerKbFee(Value.valueOf(EthTest, BigInteger.valueOf(1_000_000_000)))
        val tx = acc.createTx(to, Value.valueOf(EthTest, BigInteger.ONE), fee, null) as EthTransaction
        assertEquals(BigInteger.valueOf(56_387), tx.gasLimit)

        val max = acc.calculateMaxSpendableAmount(fee.feePerKb, to, null)
        assertEquals(BigInteger.TEN.pow(18) - BigInteger.valueOf(56_387L * 1_000_000_000), max.value)

        val custom = acc.createTx(to, Value.valueOf(EthTest, BigInteger.ONE), fee,
            EthTransactionData(gasLimit = BigInteger.valueOf(100_000))) as EthTransaction
        assertEquals(BigInteger.valueOf(100_000), custom.gasLimit)
    }

    @Test
    fun `estimates are cached per recipient`() {
        val node = FakeNode()
        val acc = account(node)
        acc.estimateGasLimit(contract, null)
        acc.estimateGasLimit(contract.lowercase(), "0x")
        assertEquals(1, node.calls)
    }
}
