package com.mycelium.wapi.wallet.eth

import java.math.BigInteger

/** Outcome of [EthAccount.estimateGasLimit]. */
sealed class GasLimitEstimate {
    /** Gas limit to use: the node's estimate with margin, clamped to the intrinsic floor and the EIP-7825 cap. */
    data class Limit(val gasLimit: BigInteger) : GasLimitEstimate()

    /** The node simulated the transfer and it reverts: sending would only burn the fee. */
    object WillRevert : GasLimitEstimate()
}
