package io.github.leonarddon.quanttrading.viewmodel

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.leonarddon.quanttrading.MyApp
import io.github.leonarddon.quanttrading.data.LocalStateRepository
import io.github.leonarddon.quanttrading.model.PriceAlert
import io.github.leonarddon.quanttrading.model.PriceAlertDirection
import io.github.leonarddon.quanttrading.model.StockBoardPolicy
import io.github.leonarddon.quanttrading.model.StockBoardSnapshot
import io.github.leonarddon.quanttrading.model.StockFilterCriteria
import io.github.leonarddon.quanttrading.model.StockFilterPolicy
import io.github.leonarddon.quanttrading.model.StockInfo
import io.github.leonarddon.quanttrading.model.StockSearchIndex
import io.github.leonarddon.quanttrading.model.hasMovingAverageData
import io.github.leonarddon.quanttrading.network.MarketDataResult
import io.github.leonarddon.quanttrading.network.MarketDataRepository
import io.github.leonarddon.quanttrading.util.NotificationHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class StockSelectViewModel : ViewModel() {

    private val _stocks = MutableLiveData<List<StockInfo>>()
    val stocks: LiveData<List<StockInfo>> = _stocks

    private val _isLoading = MutableLiveData<Boolean>()
    val isLoading: LiveData<Boolean> = _isLoading

    private val _error = MutableLiveData<String?>()
    val error: LiveData<String?> = _error

    private val _dataStatus = MutableLiveData<String?>()
    val dataStatus: LiveData<String?> = _dataStatus

    private val _criteriaState = MutableLiveData(StockFilterCriteria())
    val criteriaState: LiveData<StockFilterCriteria> = _criteriaState

    private val _watchlistCodes = MutableLiveData<Set<String>>(emptySet())
    val watchlistCodes: LiveData<Set<String>> = _watchlistCodes

    private val _boardSnapshot = MutableLiveData<StockBoardSnapshot?>()
    val boardSnapshot: LiveData<StockBoardSnapshot?> = _boardSnapshot

    private var allStocks: List<StockInfo> = emptyList()
    private var keyword: String = ""
    private var searchJob: Job? = null
    private var searchStocks: List<StockInfo> = emptyList()
    private var searchStatus: String = ""
    private var criteria = StockFilterCriteria()
    private var baseDataStatus: String = ""
    private var watchlistCodeSet: Set<String> = emptySet()

    private val hotStockCodes = StockSearchIndex.defaultCodes()

    private val industryFilters = setOf("科技", "消费", "金融", "新能源", "医药")

    init {
        loadStocks()
    }

    fun getFilterOptions(): List<String> {
        return listOf(
            "全部", StockFilterPolicy.WATCHLIST_FILTER, "涨幅榜", "跌幅榜", "成交额", "放量", "均线强势", "低市盈率", "低市净率", "大市值",
            "科技", "消费", "金融", "新能源", "医药",
            "多因子", "主力资金", "龙虎榜", "每日样本池"
        )
    }

    fun loadStocks() {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            criteria = LocalStateRepository.getStockFilter()
            _criteriaState.value = criteria
            refreshWatchlistState()
            val quoteCodes = (hotStockCodes + watchlistCodeSet.toList()).distinct()

            try {
                when (val quoteResult = MarketDataRepository.getQuoteResult(quoteCodes)) {
                    is MarketDataResult.Success -> {
                        val result = quoteResult.data
                        if (result.isEmpty()) {
                            allStocks = getFallbackData()
                            baseDataStatus = "多源 quote 暂无可用行情，当前展示离线样本数据。"
                        } else {
                            if (!quoteResult.isCached) refreshTriggeredAlerts(result)
                            val enriched = attachMovingAverages(result)
                            allStocks = enriched.stocks
                            val maCount = allStocks.count { it.hasMovingAverageData() }
                            baseDataStatus = buildDataSourceStatus(
                                quoteSource = quoteResult.source,
                                maSource = enriched.source,
                                maCount = maCount,
                                total = allStocks.size,
                                warnings = quoteResult.warnings + enriched.warnings
                            )
                        }
                    }
                    is MarketDataResult.Failure -> {
                        allStocks = getFallbackData()
                        baseDataStatus = "${quoteResult.message}，当前展示离线样本数据。"
                        _error.value = "行情请求失败，已切换离线样本。"
                    }
                }
                applyCurrentFilter()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                allStocks = getFallbackData()
                baseDataStatus = "实时行情暂不可用，当前展示离线样本数据。"
                _error.value = "网络请求失败，已切换离线样本。"
                applyCurrentFilter()
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun searchStocks(input: String) {
        searchJob?.cancel()
        val query = input.trim()
        keyword = query
        searchStocks = emptyList()
        if (query.isBlank()) {
            applyCurrentFilter()
            return
        }

        val exactCode = query.matches(Regex("\\d{6}"))
        val codes = if (exactCode) listOf(query) else StockSearchIndex.searchCodes(query)
        searchStatus = if (codes.isEmpty()) {
            "未在本机股票索引中匹配“$query”。可输入 6 位股票代码，或搜索名称、拼音简写。"
        } else {
            "正在查询“$query”的行情…"
        }
        applyCurrentFilter()
        if (codes.isEmpty()) return

        searchJob = viewModelScope.launch {
            val quoteResult = MarketDataRepository.getQuoteResult(codes)
            if (quoteResult is MarketDataResult.Success && !quoteResult.isCached && quoteResult.data.isNotEmpty()) {
                refreshTriggeredAlerts(quoteResult.data)
                val enriched = attachMovingAverages(quoteResult.data)
                if (keyword != query) return@launch
                searchStocks = enriched.stocks
                searchStatus = buildDataSourceStatus(
                    quoteSource = quoteResult.source,
                    maSource = enriched.source,
                    maCount = enriched.stocks.count { it.hasMovingAverageData() },
                    total = enriched.stocks.size,
                    warnings = quoteResult.warnings + enriched.warnings
                )
            } else {
                if (keyword != query) return@launch
                val reason = (quoteResult as? MarketDataResult.Failure)?.message ?: "多源 quote 暂无可用行情"
                searchStatus = "$reason，当前不展示离线搜索结果。"
            }
            applyCurrentFilter()
        }
    }

    fun filterByCategory(category: String): Boolean {
        criteria = criteria.copy(
            sortMode = category,
            industry = category.takeIf { it in industryFilters }
        )
        viewModelScope.launch {
            LocalStateRepository.saveStockFilter(criteria)
        }
        _criteriaState.value = criteria
        applyCurrentFilter()
        return true
    }

    fun applyAdvancedFilter(
        minChangePercent: Double?,
        minVolume: Long?,
        minTurnover: Double?,
        maxPe: Double?,
        maxPb: Double?,
        minMarketCap: Double?
    ) {
        criteria = criteria.copy(
            minChangePercent = minChangePercent,
            minVolume = minVolume,
            minTurnover = minTurnover,
            maxPe = maxPe,
            maxPb = maxPb,
            minMarketCap = minMarketCap
        )
        viewModelScope.launch {
            LocalStateRepository.saveStockFilter(criteria)
        }
        _criteriaState.value = criteria
        applyCurrentFilter()
    }

    fun clearFilters() {
        criteria = StockFilterCriteria()
        viewModelScope.launch {
            LocalStateRepository.saveStockFilter(criteria)
        }
        _criteriaState.value = criteria
        applyCurrentFilter()
    }

    fun getCurrentCriteria(): StockFilterCriteria {
        return criteria
    }

    fun refresh() {
        loadStocks()
    }

    fun toggleWatchlist(stock: StockInfo) {
        viewModelScope.launch {
            val isWatched = stock.code in watchlistCodeSet
            if (isWatched) {
                LocalStateRepository.removeWatchlistStock(stock.code)
                watchlistCodeSet = watchlistCodeSet - stock.code
                _error.value = "${stock.name} 已移出自选池"
            } else {
                LocalStateRepository.addWatchlistStock(stock)
                watchlistCodeSet = watchlistCodeSet + stock.code
                _error.value = "${stock.name} 已加入自选池"
            }
            _watchlistCodes.value = watchlistCodeSet
            applyCurrentFilter()
        }
    }

    suspend fun getPriceAlert(code: String): PriceAlert? {
        return LocalStateRepository.getPriceAlert(code)
    }

    fun savePriceAlert(stock: StockInfo, targetPrice: Double, direction: PriceAlertDirection) {
        viewModelScope.launch {
            if (targetPrice <= 0.0) {
                _error.value = "目标价需要大于 0"
                return@launch
            }
            LocalStateRepository.savePriceAlert(stock, targetPrice, direction)
            _error.value = "${stock.name} 本机目标价提醒已保存"
        }
    }

    fun deletePriceAlert(code: String, name: String) {
        viewModelScope.launch {
            LocalStateRepository.deletePriceAlert(code)
            _error.value = "$name 本机目标价提醒已删除"
        }
    }

    fun clearError() {
        _error.value = null
    }

    private suspend fun refreshWatchlistState() {
        watchlistCodeSet = LocalStateRepository.getWatchlistCodes().toSet()
        _watchlistCodes.value = watchlistCodeSet
    }

    private fun applyCurrentFilter() {
        _boardSnapshot.value = StockBoardPolicy.summarize(allStocks)
        val result = StockFilterPolicy.filter(
            stocks = if (keyword.isBlank()) allStocks else searchStocks,
            keyword = "",
            criteria = criteria,
            watchlistCodes = watchlistCodeSet
        )
        val filtered = result.stocks
        val effectiveSortMode = result.effectiveSortMode

        _dataStatus.value = when {
            keyword.isNotBlank() && searchStocks.isEmpty() -> searchStatus
            result.watchlistEmpty -> {
                "自选池为空。可在股票卡片右上角点星标加入，自选记录会保存在本机。"
            }
            effectiveSortMode == StockFilterPolicy.WATCHLIST_FILTER -> {
                "${currentDataStatus()}\n自选池已保存 ${watchlistCodeSet.size} 只，当前条件可展示 ${filtered.size} 只；仅作本机跟踪和研究参考。"
            }
            result.sourceRequired -> {
                "$effectiveSortMode 需要接入专门合规数据源，当前不展示模拟名单。"
            }
            effectiveSortMode == "多因子" -> {
                "${currentDataStatus()}\n当前条件：PE 1-35、PB 0.1-6，并按涨跌幅和估值排序；仅基于当前行情池可用字段。"
            }
            effectiveSortMode == "每日样本池" -> {
                "${currentDataStatus()}\n当前条件：按样本成交额、涨跌幅和估值生成本机观察池，不代表全市场精选。"
            }
            result.movingAverageUnavailable -> {
                "均线筛选需要历史 K 线数据源；当前历史 K 线暂不可用，不展示模拟均线结果。"
            }
            effectiveSortMode == "均线强势" -> {
                "${currentDataStatus()}\n当前条件：现价 >= MA5 >= MA10 >= MA20，仅作数据观察。"
            }
            else -> currentDataStatus()
        }
        _stocks.value = filtered
    }

    private suspend fun attachMovingAverages(stocks: List<StockInfo>): MovingAverageAttachResult {
        val averageResult = MarketDataRepository.getMovingAveragesResult(stocks.map { it.code })
        val movingAverages = averageResult.getOrNull().orEmpty()
        val enrichedStocks = stocks.map { stock ->
            movingAverages[stock.code]?.let { averages ->
                stock.copy(
                    ma5 = averages.ma5,
                    ma10 = averages.ma10,
                    ma20 = averages.ma20
                )
            } ?: stock
        }
        return MovingAverageAttachResult(
            stocks = enrichedStocks,
            source = averageResult.sourceOrNull(),
            warnings = when (averageResult) {
                is MarketDataResult.Success -> averageResult.warnings
                is MarketDataResult.Failure -> listOf(averageResult.message)
            }
        )
    }

    private fun currentDataStatus(): String = if (keyword.isBlank()) baseDataStatus else searchStatus

    private suspend fun refreshTriggeredAlerts(stocks: List<StockInfo>) {
        if (!NotificationHelper.canPostNotifications(MyApp.instance)) return
        val triggers = LocalStateRepository.consumeTriggeredPriceAlerts(stocks)
        triggers.forEach { trigger ->
            NotificationHelper.showPriceAlert(MyApp.instance, trigger)
        }
    }

    private fun getFallbackData(): List<StockInfo> {
        return listOf(
            StockInfo("600519", "贵州茅台", 1680.50, 1.25, 28500, 21000.0, 28.5, 8.2, industry = "消费", turnover = 210.0),
            StockInfo("000858", "五粮液", 145.80, -0.85, 52000, 5600.0, 22.3, 4.5, industry = "消费", turnover = 56.0),
            StockInfo("300750", "宁德时代", 185.60, 2.15, 89000, 8200.0, 18.6, 3.8, industry = "新能源", turnover = 82.0),
            StockInfo("002594", "比亚迪", 245.30, 0.95, 67000, 7100.0, 25.4, 5.2, industry = "新能源", turnover = 71.0),
            StockInfo("600036", "招商银行", 32.15, -1.20, 125000, 8100.0, 5.8, 0.85, industry = "金融", turnover = 81.0),
            StockInfo("300059", "东方财富", 15.20, 1.10, 180000, 2600.0, 30.2, 4.0, industry = "科技", turnover = 44.0),
            StockInfo("300760", "迈瑞医疗", 285.00, 0.35, 24000, 3500.0, 29.5, 7.1, industry = "医药", turnover = 38.0)
        )
    }

    private fun buildDataSourceStatus(
        quoteSource: String,
        maSource: String?,
        maCount: Int,
        total: Int,
        warnings: List<String>
    ): String {
        val warningText = warnings.distinct().take(2).joinToString("；")
        val base = "行情来自 $quoteSource，筛选基于当前股票池；均线来自 ${maSource ?: "暂无可用 K 线"} $maCount/$total。"
        return if (warningText.isBlank()) base else "$base\n数据源提示：$warningText。"
    }

    private data class MovingAverageAttachResult(
        val stocks: List<StockInfo>,
        val source: String?,
        val warnings: List<String>
    )
}
