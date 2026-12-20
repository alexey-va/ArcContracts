package ru.arc.contracts

import dev.unnm3d.rediseconomy.api.RedisEconomyAPI
import dev.unnm3d.rediseconomy.currency.Currency
import net.milkbowl.vault.economy.EconomyResponse
import org.bukkit.Bukkit
import org.bukkit.plugin.PluginManager
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull

/** Immutable main-thread identity for one submission, including settlement after logout. */
internal class ContractSeller(val id: UUID, val name: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ContractSeller>
}

internal class ContractPayments(val status: String, val gateway: ContractPaymentGateway? = null)

/** Main-thread preparation. Keep the optional API out of the absent-plugin branch and the storage worker. */
internal fun prepareContractPayments(plugins: PluginManager): ContractPayments {
    if (!plugins.isPluginEnabled("RedisEconomy")) return ContractPayments("plugin_unavailable")
    return try {
        RedisEconomyContractPaymentGateway.prepare()
    } catch (_: LinkageError) {
        ContractPayments("api_incompatible")
    } catch (_: RuntimeException) {
        ContractPayments("api_unavailable")
    }
}

/** RedisEconomy adapter; a provider mutation is attempted at most once. */
class RedisEconomyContractPaymentGateway(
    private val playerName: suspend (UUID) -> String? = { id -> onBukkitMain { Bukkit.getPlayer(id)?.name } },
    private val apiProvider: () -> RedisEconomyAPI? = RedisEconomyAPI::getAPI,
) : ContractPaymentGateway {
    override suspend fun balanceMinor(playerId: String): Long? {
        val uuid = parsePlayer(playerId) ?: return null
        val currency = apiProvider()?.defaultCurrency ?: return null
        return remoteBalanceMinor(currency, uuid)
    }

    override suspend fun deposit(
        playerId: String,
        amountMinor: Long,
        reason: String,
    ): ContractPaymentEvidence {
        require(amountMinor > 0L) { "Contract payout must be positive" }
        val uuid = parsePlayer(playerId)
            ?: return ContractPaymentEvidence(false, null, "invalid_player_id")
        val currency = apiProvider()?.defaultCurrency
            ?: return ContractPaymentEvidence(false, null, "provider_unavailable")

        val remoteBefore = remoteBalanceMinor(currency, uuid)
            ?: return ContractPaymentEvidence(null, null, "provider_remote_balance_unavailable")
        val cachedBefore = runCatching { currency.getBalance(uuid).toContractEvidenceMinor() }.getOrNull()
            ?: return ContractPaymentEvidence(null, null, "provider_balance_unavailable")
        if (cachedBefore != remoteBefore) {
            return ContractPaymentEvidence(false, remoteBefore, "provider_balance_changed_before_call")
        }
        val expectedAfter = runCatching { Math.addExact(remoteBefore, amountMinor) }.getOrNull()
            ?: return ContractPaymentEvidence(false, remoteBefore, "provider_balance_overflow")

        val amount = BigDecimal.valueOf(amountMinor, 2).toDouble()
        // UUID overloads update the username index and broadcast the supplied name to other servers.
        val accountName = playerName(uuid)?.takeIf(String::isNotBlank)
            ?: return ContractPaymentEvidence(false, remoteBefore, "player_name_unavailable")
        val response: EconomyResponse =
            try {
                currency.depositPlayer(uuid, accountName, amount, reason)
            } catch (_: Throwable) {
                return ContractPaymentEvidence(
                    providerAccepted = null,
                    balanceAfterMinor = remoteBalanceMinor(currency, uuid),
                    failureCode = "provider_threw",
                )
            }

        val remoteAfter = if (response.transactionSuccess()) {
            confirmRemoteBalance(currency, uuid, expectedAfter)
        } else {
            remoteBalanceMinor(currency, uuid)
        }
        if (response.transactionSuccess() && remoteAfter == expectedAfter) {
            return ContractPaymentEvidence(true, remoteAfter)
        }
        if (!response.transactionSuccess() && remoteAfter == remoteBefore) {
            return ContractPaymentEvidence(false, remoteAfter, "provider_rejected")
        }
        return ContractPaymentEvidence(
            providerAccepted = null,
            balanceAfterMinor = remoteAfter,
            failureCode = when {
                !response.transactionSuccess() -> "provider_rejection_balance_unconfirmed"
                remoteAfter == null -> "provider_remote_confirmation_unavailable"
                else -> "provider_remote_confirmation_timeout"
            },
        )
    }

    private suspend fun confirmRemoteBalance(
        currency: Currency,
        playerId: UUID,
        expected: Long,
    ): Long? {
        var observed: Long? = null
        var failedReads = 0
        val confirmed = withTimeoutOrNull(REMOTE_CONFIRMATION_TIMEOUT_MILLIS) {
            while (observed != expected) {
                // The provider already accepted the deposit. Only repeat the balance read.
                observed = remoteBalanceMinor(currency, playerId)
                if (observed == null && ++failedReads >= MAX_FAILED_CONFIRMATION_READS) {
                    return@withTimeoutOrNull null
                }
                if (observed != expected) delay(REMOTE_CONFIRMATION_DELAY_MILLIS)
            }
            observed
        }
        return confirmed ?: observed
    }

    private suspend fun remoteBalanceMinor(currency: Currency, playerId: UUID): Long? {
        val remote =
            withTimeoutOrNull(REMOTE_CONFIRMATION_TIMEOUT_MILLIS) {
                awaitRemoteBalance(currency, playerId)
            } ?: return null
        return remote.toContractEvidenceMinor()
    }

    private suspend fun awaitRemoteBalance(currency: Currency, playerId: UUID): Double? =
        runCatching { currency.getAccountRedis(playerId).toCompletableFuture().await() }.getOrNull()

    private fun parsePlayer(playerId: String): UUID? =
        runCatching { UUID.fromString(playerId) }.getOrNull()

    companion object {
        internal fun prepare(): ContractPayments {
            if (RedisEconomyAPI.getAPI()?.defaultCurrency == null) return ContractPayments("api_unavailable")
            val gateway = RedisEconomyContractPaymentGateway(playerName = { id ->
                coroutineContext[ContractSeller]?.takeIf { it.id == id }?.name
            })
            return ContractPayments("ready", gateway)
        }

        private const val REMOTE_CONFIRMATION_TIMEOUT_MILLIS = 5_000L
        private const val REMOTE_CONFIRMATION_DELAY_MILLIS = 50L
        private const val MAX_FAILED_CONFIRMATION_READS = 3
    }
}

/** RedisEconomy stores balances as doubles; contract evidence is integer cents. */
private fun Double.toContractEvidenceMinor(): Long? {
    if (!isFinite()) return null
    return runCatching {
        BigDecimal.valueOf(this)
            .movePointRight(2)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
    }.getOrNull()
}
