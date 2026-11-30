package io.github.leonarddon.quanttrading.model

import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.sin

object OfflineBacktestSample {
    const val code = "SAMPLE"
    const val label = "离线合成样本"
    val start: LocalDate = LocalDate.of(2024, 5, 1)
    val end: LocalDate = LocalDate.of(2024, 10, 31)

    fun klines(): List<DailyKline> = generateSequence(LocalDate.of(2024, 1, 1)) { it.plusDays(1) }
        .takeWhile { it <= end }
        .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }
        .mapIndexed { index, date ->
            val close = 100.0 + index * 0.03 + 6.0 * sin(index / 7.0)
            val open = close - 0.5 * sin(index / 3.0)
            DailyKline(
                code = code, date = date.toString(), open = open, close = close,
                high = maxOf(open, close) + 1, low = minOf(open, close) - 1,
                volume = 1_000_000L + (index % 17) * 50_000L
            )
        }.toList()
}
