package studio.otherstuff.ambulando.core.managedai

import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AiUsage(
    val owner: Owner,
    val available: String,
    val held: String,
    val monthly: String,
    val purchased: String,
    val trial: String,
    val adopted: String,
    val debt: String,
    val daily: List<Spend>,
    @SerialName("monthly_spend") val monthlySpend: List<Spend>,
    val agents: List<Spend>,
    val models: List<Spend>,
    val history: List<Entry>,
    @SerialName("next_before") val nextBefore: String?,
) {
    @Serializable data class Owner(val kind: String, val npub: String)
    @Serializable data class Spend(val key: String, val spend: String, val tokens: Long?)
    @Serializable data class Entry(
        val id: String, val at: String, val kind: String, val delta: String,
        val agent: String?, val model: String?, val tokens: Long?,
    )
}

private val usageJson = Json { ignoreUnknownKeys = true }
private val ledgerId = Regex("[1-9][0-9]{0,38}")
private val pico = Regex("-?[0-9]{1,40}")
internal fun validLedgerId(id: String) = ledgerId.matches(id)

internal fun decodeUsage(bytes: ByteArray, npub: String, before: String?): AiUsage {
    val page = usageJson.decodeFromString<AiUsage>(bytes.decodeToString())
    with(page) {
        require(owner == AiUsage.Owner("person", npub))
        require(listOf(available, held, monthly, purchased, trial, adopted, debt).all(pico::matches))
        for (rows in listOf(daily, monthlySpend, agents, models)) {
            require(rows.all { pico.matches(it.spend) && (it.tokens ?: 0) >= 0 })
        }
        var upper = before?.toBigInteger()
        for (entry in history) {
            require(validLedgerId(entry.id) && pico.matches(entry.delta) && (entry.tokens ?: 0) >= 0)
            Instant.parse(entry.at)
            val id = entry.id.toBigInteger()
            require(upper == null || id < upper)
            upper = id
        }
        require(nextBefore == null || (history.isNotEmpty() && nextBefore == history.last().id))
    }
    return page
}
