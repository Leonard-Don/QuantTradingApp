package io.github.leonarddon.quanttrading.model

import java.time.Instant
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

internal object MarketQuoteTime {
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val tencentFormat = DateTimeFormatter.ofPattern("uuuuMMddHHmmss")
        .withResolverStyle(ResolverStyle.STRICT)

    fun tencent(field: String?): Instant? = runCatching {
        LocalDateTime.parse(field.orEmpty(), tencentFormat).atZone(zone).toInstant()
    }.getOrNull()

    fun sina(date: String?, time: String?): Instant? = runCatching {
        LocalDateTime.parse("${date.orEmpty()}T${time.orEmpty()}").atZone(zone).toInstant()
    }.getOrNull()

    fun commonTradingDate(stocks: List<StockInfo>, collectedOn: LocalDate): LocalDate? {
        val dates = stocks.map { it.quotedAt?.atZone(zone)?.toLocalDate() }.distinct()
        return dates.singleOrNull()?.takeIf {
            it <= collectedOn && it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY
        }
    }
}
