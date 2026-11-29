package io.github.leonarddon.quanttrading.viewmodel

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.leonarddon.quanttrading.data.LocalStateRepository
import io.github.leonarddon.quanttrading.model.HistoricalBacktestPolicy
import io.github.leonarddon.quanttrading.model.OfflineBacktestSample
import io.github.leonarddon.quanttrading.model.QuantDiagnosticPolicy
import io.github.leonarddon.quanttrading.model.QuantDiagnosticReport
import io.github.leonarddon.quanttrading.model.QuantSignal
import io.github.leonarddon.quanttrading.model.QuantFormulaPolicy
import io.github.leonarddon.quanttrading.model.Strategy
import io.github.leonarddon.quanttrading.model.StockInfo
import io.github.leonarddon.quanttrading.network.MarketDataResult
import io.github.leonarddon.quanttrading.network.MarketDataRepository
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

class QuantViewModel : ViewModel() {

    private val _strategies = MutableLiveData<List<Strategy>>()
    val strategies: LiveData<List<Strategy>> = _strategies

    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

    private val _selectedStrategy = MutableLiveData<Strategy>()
    val selectedStrategy: LiveData<Strategy> = _selectedStrategy

    private val _backtestResult = MutableLiveData<BacktestResult?>()
    val backtestResult: LiveData<BacktestResult?> = _backtestResult

    private val _backtestError = MutableLiveData<String?>()
    val backtestError: LiveData<String?> = _backtestError

    private val _quantSignals = MutableLiveData<List<QuantSignal>>()
    val quantSignals: LiveData<List<QuantSignal>> = _quantSignals

    private val _signalStatus = MutableLiveData<String>()
    val signalStatus: LiveData<String> = _signalStatus

    private val _diagnosticReport = MutableLiveData<QuantDiagnosticReport?>()
    val diagnosticReport: LiveData<QuantDiagnosticReport?> = _diagnosticReport

    private val allStrategies = mutableListOf<Strategy>()
    private val testedTemplates = mutableMapOf<String, Strategy>()

    private val signalSampleCodes = listOf(
        "600519", "000858", "000333", "600036", "300750",
        "002594", "002475", "300059", "600030", "002415"
    )

    init {
        loadStrategies()
    }

    fun loadStrategies() {
        viewModelScope.launch {
            _isLoading.value = true
            allStrategies.clear()
            allStrategies.addAll(LocalStateRepository.getCustomStrategies())
            allStrategies.addAll(getSeedStrategies().map { testedTemplates[it.id] ?: it })
            _strategies.value = allStrategies.toList()
            refreshDiagnosticReport()
            loadQuantSignals()
            _isLoading.value = false
        }
    }

    fun selectStrategy(strategy: Strategy) {
        _selectedStrategy.value = strategy
    }

    fun runBacktest(
        strategyId: String,
        stockCode: String = DEFAULT_BACKTEST_CODE,
        startDate: String = LocalDate.now().minusYears(1).toString(),
        endDate: String = LocalDate.now().toString(),
        offlineSample: Boolean = false
    ) {
        viewModelScope.launch {
            _isLoading.value = true
            _backtestError.value = null

            val strategy = allStrategies.find { it.id == strategyId }
            if (strategy == null) {
                _backtestError.value = "未找到要回测的模型"
                _isLoading.value = false
                return@launch
            }
            val fallbackEnd = LocalDate.now()
            val parsedEnd = runCatching { LocalDate.parse(endDate) }.getOrDefault(fallbackEnd)
            val parsedStart = runCatching { LocalDate.parse(startDate) }.getOrDefault(parsedEnd.minusYears(1))
            val start = if (offlineSample) OfflineBacktestSample.start
                else if (parsedStart.isAfter(parsedEnd)) parsedEnd.minusYears(1) else parsedStart
            val end = if (offlineSample) OfflineBacktestSample.end else parsedEnd
            val code = if (offlineSample) OfflineBacktestSample.code else stockCode
            val warmupStart = start.minusDays(BACKTEST_WARMUP_DAYS)
            val data = if (offlineSample) {
                MarketDataResult.Success(OfflineBacktestSample.klines(), OfflineBacktestSample.label)
            } else {
                MarketDataRepository.getDailyKlinesResult(code, warmupStart, end)
            }

            when (val klineResult = data) {
                is MarketDataResult.Failure -> {
                    _backtestError.value = "${klineResult.message}，历史模拟无法生成。"
                    _isLoading.value = false
                    return@launch
                }
                is MarketDataResult.Success -> {
                    val result = HistoricalBacktestPolicy.run(strategy, klineResult.data, start, end)
                    if (result == null) {
                        _backtestError.value = "K 线样本不足，至少需要约 80 个交易日含预热数据。"
                        _isLoading.value = false
                        return@launch
                    }
                    val metrics = result.metrics
                    if (!offlineSample) {
                        val actualDates = klineResult.data.mapNotNull { runCatching { LocalDate.parse(it.date) }.getOrNull() }
                            .filter { it in start..end }
                        val gains = result.trades.sumOf { it.returnPercent.coerceAtLeast(0.0) }
                        val losses = -result.trades.sumOf { it.returnPercent.coerceAtMost(0.0) }
                        val tested = strategy.copy(
                            winRate = metrics.winRate,
                            maxDrawdown = metrics.maxDrawdown,
                            sharpeRatio = metrics.sharpeRatio,
                            annualReturn = metrics.annualizedReturn,
                            totalTrades = metrics.totalTrades,
                            profitFactor = if (losses > 0) gains / losses else 0.0,
                            backtestSample = "$code · ${actualDates.minOrNull() ?: start} 至 ${actualDates.maxOrNull() ?: end} · ${klineResult.source}"
                        )
                        if ("自定义" in strategy.tags) {
                            LocalStateRepository.updateCustomStrategyBacktest(tested)
                        } else {
                            testedTemplates[strategyId] = tested
                        }
                        val index = allStrategies.indexOfFirst { it.id == strategyId }
                        if (index >= 0) allStrategies[index] = tested
                        _strategies.value = allStrategies.toList()
                        refreshDiagnosticReport()
                    }
                    _backtestResult.value = BacktestResult(
                        strategyId = strategyId,
                        strategyName = strategy.name,
                        stockCode = code,
                        startDate = start.toString(),
                        endDate = end.toString(),
                        totalReturn = metrics.totalReturn.toFloat(),
                        maxDrawdown = metrics.maxDrawdown.toFloat(),
                        sharpeRatio = metrics.sharpeRatio.toFloat(),
                        winRate = metrics.winRate.toFloat(),
                        totalTrades = metrics.totalTrades,
                        profitTrades = metrics.profitTrades,
                        annualizedReturn = metrics.annualizedReturn.toFloat(),
                        sampleDays = result.sampleDays,
                        dataSource = klineResult.source,
                        dataStatus = "基于 ${klineResult.source} 日线、收盘价信号、全仓进出和单边 0.15% 成本估算。"
                    )
                }
            }
            _isLoading.value = false
        }
    }

    fun clearBacktestResult() {
        _backtestResult.value = null
    }

    fun clearBacktestError() {
        _backtestError.value = null
    }

    fun createCustomStrategy(name: String, description: String, formula: String): Strategy {
        val strategy = Strategy(
            id = UUID.randomUUID().toString(),
            name = name,
            description = description,
            formula = formula,
            tags = listOf("自定义", "公式")
        )
        allStrategies.add(0, strategy)
        _strategies.value = allStrategies.toList()
        refreshDiagnosticReport()
        viewModelScope.launch {
            LocalStateRepository.saveCustomStrategy(strategy)
        }
        return strategy
    }

    fun isFormulaAllowed(formula: String): Boolean {
        return QuantFormulaPolicy.isAllowed(formula)
    }

    fun formulaValidationMessage(formula: String): String? {
        return QuantFormulaPolicy.rejectionReason(formula)
    }

    private suspend fun loadQuantSignals() {
        val quoteResult = MarketDataRepository.getQuoteResult(signalSampleCodes)
        val quotes = quoteResult.getOrNull().orEmpty()
        if (quoteResult is MarketDataResult.Failure) {
            _quantSignals.value = emptyList()
            _signalStatus.value = "${quoteResult.message}，模型信号观察暂不展示离线模拟结果。"
            refreshDiagnosticReport(emptyList())
            return
        }
        if (quotes.isEmpty()) {
            _quantSignals.value = emptyList()
            _signalStatus.value = "腾讯 quote 暂无可用行情，模型信号观察不展示离线模拟结果。"
            refreshDiagnosticReport(emptyList())
            return
        }

        val averageResult = MarketDataRepository.getMovingAveragesResult(quotes.map { it.code })
        val averages = averageResult.getOrNull().orEmpty()
        val signals = quotes.mapNotNull { stock ->
            val average = averages[stock.code] ?: return@mapNotNull null
            buildQuantSignal(
                stock.copy(
                    ma5 = average.ma5,
                    ma10 = average.ma10,
                    ma20 = average.ma20
                )
            )
        }
            .sortedByDescending { it.strength }
            .take(3)

        _quantSignals.value = signals
        refreshDiagnosticReport(signals)
        _signalStatus.value = if (signals.isEmpty()) {
            val reason = (averageResult as? MarketDataResult.Failure)?.message ?: "历史 K 线暂不可用"
            "$reason，当前不展示模型信号观察。"
        } else {
            val quoteSource = quoteResult.sourceOrNull() ?: "多源 quote"
            val averageSource = averageResult.sourceOrNull() ?: "多源 K 线"
            "基于当前样本 quote、成交额和复权日线均线生成，仅展示前三项用于模型状态观察。行情源：$quoteSource；均线源：$averageSource。"
        }
    }

    private fun refreshDiagnosticReport(signals: List<QuantSignal> = _quantSignals.value.orEmpty()) {
        _diagnosticReport.value = QuantDiagnosticPolicy.evaluate(allStrategies.toList(), signals)
    }

    private fun buildQuantSignal(stock: StockInfo): QuantSignal {
        val trendScore = when {
            stock.price >= stock.ma5 && stock.ma5 >= stock.ma10 && stock.ma10 >= stock.ma20 -> 46
            stock.price >= stock.ma10 && stock.ma10 >= stock.ma20 -> 34
            stock.price >= stock.ma20 -> 24
            else -> 14
        }
        val amountScore = when {
            stock.turnover >= 80 -> 24
            stock.turnover >= 30 -> 18
            stock.turnover >= 10 -> 12
            else -> 6
        }
        val volatilityScore = when {
            kotlin.math.abs(stock.changePercent) <= 3 -> 18
            kotlin.math.abs(stock.changePercent) <= 7 -> 12
            else -> 6
        }
        val strength = (trendScore + amountScore + volatilityScore).coerceIn(0, 100)
        val modelState = when {
            trendScore >= 46 && amountScore >= 18 -> "趋势强度观察"
            trendScore >= 34 -> "均线修复观察"
            volatilityScore <= 6 -> "波动放大观察"
            else -> "震荡样本观察"
        }
        return QuantSignal(
            code = stock.code,
            name = stock.name,
            modelName = "均线-量能模型",
            strength = strength,
            state = modelState,
            factors = listOf(
                "MA5 ${String.format(Locale.CHINA, "%.2f", stock.ma5)} / MA20 ${String.format(Locale.CHINA, "%.2f", stock.ma20)}",
                "成交额 ${String.format(Locale.CHINA, "%.2f", stock.turnover)}亿",
                "涨跌幅 ${if (stock.changePercent >= 0) "+" else ""}${String.format(Locale.CHINA, "%.2f", stock.changePercent)}%"
            )
        )
    }

    private fun getSeedStrategies(): List<Strategy> {
        return listOf(
            Strategy(
                id = "1",
                name = "趋势观察模型",
                description = "基于均线排列和动量变化记录趋势强弱，用于历史样本复盘，不输出具体交易指令。",
                formula = "close > ma20 && volume > avg_volume_5",
                tags = listOf("趋势", "均线")
            ),
            Strategy(
                id = "2",
                name = "均值回归观察模型",
                description = "记录价格相对均线和布林带的位置变化，适合做震荡样本的历史统计。",
                formula = "close < lower_band || close > upper_band",
                tags = listOf("震荡", "布林带")
            ),
            Strategy(
                id = "3",
                name = "动量强弱观察模型",
                description = "跟踪样本股票的相对强弱、成交额变化和波动区间，只用于研究参考。",
                formula = "close / ma60 > 1.08 && turnover > avg_turnover_20",
                tags = listOf("动量", "强弱")
            ),
            Strategy(
                id = "4",
                name = "网格记录模型",
                description = "在历史震荡样本中记录网格间距、波动和执行偏差，用于观察纪律和风险暴露。",
                formula = "abs(close - ma20) / ma20 < 0.08",
                tags = listOf("网格", "震荡")
            ),
            Strategy(
                id = "5",
                name = "多因子选股模型",
                description = "综合估值、成长、动量等因子做样本排序，用于观察因子稳定性和阶段适用性。",
                formula = "pe < 35 && pb < 6 && turnover > avg_turnover_20",
                tags = listOf("多因子", "价值")
            )
        )
    }

    data class BacktestResult(
        val strategyId: String,
        val strategyName: String,
        val stockCode: String,
        val startDate: String,
        val endDate: String,
        val totalReturn: Float,
        val maxDrawdown: Float,
        val sharpeRatio: Float,
        val winRate: Float,
        val totalTrades: Int,
        val profitTrades: Int,
        val annualizedReturn: Float,
        val sampleDays: Int,
        val dataSource: String,
        val dataStatus: String
    )

    private companion object {
        const val DEFAULT_BACKTEST_CODE = "600519"
        const val BACKTEST_WARMUP_DAYS = 140L
    }
}
