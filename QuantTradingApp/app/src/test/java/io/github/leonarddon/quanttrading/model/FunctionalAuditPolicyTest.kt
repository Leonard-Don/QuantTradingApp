package io.github.leonarddon.quanttrading.model

import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionalAuditPolicyTest {
    @Test
    fun offlineSampleRunsWithTheSameDataAndTradesEachTime() {
        val strategy = Strategy("sample", "趋势", "", formula = "close > ma20")
        val first = HistoricalBacktestPolicy.run(
            strategy, OfflineBacktestSample.klines(), OfflineBacktestSample.start, OfflineBacktestSample.end
        )
        val second = HistoricalBacktestPolicy.run(
            strategy, OfflineBacktestSample.klines(), OfflineBacktestSample.start, OfflineBacktestSample.end
        )
        assertEquals(first, second)
        assertTrue(checkNotNull(first).trades.isNotEmpty())
    }

    @Test
    fun missingOldAndFutureQuotesCannotTriggerAlerts() {
        val now = Instant.parse("2026-11-27T02:30:00Z")
        val quote = StockInfo("600519", "测试", 100.0, 0.0, 1)
        assertFalse(StockPriceAlertPolicy.isFreshQuote(quote, now))
        assertFalse(StockPriceAlertPolicy.isFreshQuote(quote.copy(quotedAt = now.minusSeconds(901)), now))
        assertFalse(StockPriceAlertPolicy.isFreshQuote(quote.copy(quotedAt = now.plusSeconds(1)), now))
        assertTrue(StockPriceAlertPolicy.isFreshQuote(quote.copy(quotedAt = now.minusSeconds(60)), now))
    }

    @Test
    fun sundayCollectionUsesTheSharedFridayTradingDate() {
        val tencent = MarketQuoteTime.tencent("20261127150000")
        val sina = MarketQuoteTime.sina("2026-11-27", "15:00:00")
        assertEquals(Instant.parse("2026-11-27T07:00:00Z"), tencent)
        assertEquals(tencent, sina)
        assertNull(MarketQuoteTime.tencent("20260230150000"))
        val stock = StockInfo("600519", "测试", 100.0, 0.0, 1, quotedAt = tencent)
        val sunday = LocalDate.of(2026, 11, 29)
        assertEquals(LocalDate.of(2026, 11, 27), MarketQuoteTime.commonTradingDate(listOf(stock), sunday))
        assertNull(MarketQuoteTime.commonTradingDate(listOf(stock, stock.copy(quotedAt = null)), sunday))
        assertNull(MarketQuoteTime.commonTradingDate(
            listOf(stock, stock.copy(quotedAt = MarketQuoteTime.tencent("20261126150000"))), sunday
        ))
    }
}
