package com.tickforge.quantlog.journal;

import com.tickforge.domain.Market;
import com.tickforge.market.FxRateService;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.QuoteHub;
import com.tickforge.market.calendar.MarketCalendar;
import com.tickforge.persistence.TradingRuntimeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class DailyReviewService {

    private final JdbcTemplate jdbc;
    private final TradingRuntimeService runtime;
    private final QuoteHub quoteHub;
    private final InstrumentCatalog catalog;
    private final MarketCalendar calendar;
    private final FxRateService fxRateService;
    private final JournalService journalService;
    private final Path reviewDir;
    private final String defaultAccountId;
    private final Map<String, String> lastAutoSaved = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public DailyReviewService(
            DataSource dataSource,
            TradingRuntimeService runtime,
            QuoteHub quoteHub,
            InstrumentCatalog catalog,
            MarketCalendar calendar,
            FxRateService fxRateService,
            JournalService journalService,
            @Value("${tickforge.review.dir:./data/reviews}") String reviewDir,
            @Value("${tickforge.account.default-id:default}") String defaultAccountId
    ) {
        this.defaultAccountId = defaultAccountId == null || defaultAccountId.isBlank() ? "default" : defaultAccountId;
        this.jdbc = new JdbcTemplate(dataSource);
        this.runtime = runtime;
        this.quoteHub = quoteHub;
        this.catalog = catalog;
        this.calendar = calendar;
        this.fxRateService = fxRateService;
        this.journalService = journalService;
        this.reviewDir = Path.of(reviewDir).toAbsolutePath();
    }

    public JournalModels.DailyReport generate(LocalDate date) {
        return new JournalModels.DailyReport(date.toString(), buildMarkdown(date), null);
    }

    public JournalModels.DailyReport generateAndSave(LocalDate date) {
        String md = buildMarkdown(date);
        try {
            Files.createDirectories(reviewDir);
            Path file = reviewDir.resolve("daily-review-" + date + ".md");
            Files.writeString(file, md, StandardCharsets.UTF_8);
            return new JournalModels.DailyReport(date.toString(), md, file.toString());
        } catch (IOException e) {
            throw new IllegalStateException("保存日报文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 收盘后自动生成一次复盘日报（默认北京时间工作日 15:45 后触发，落盘 ./data/reviews/）
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void autoGenerateAfterClose() {
        ZonedDateTime shNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));
        if (!calendar.isTradingDay(Market.CN_A, shNow.toLocalDate())) return;
        if (shNow.toLocalTime().isBefore(java.time.LocalTime.of(15, 45))) return;
        String dateKey = shNow.toLocalDate().toString();
        if (dateKey.equals(lastAutoSaved.get("CN"))) return;
        lastAutoSaved.put("CN", dateKey);
        try {
            generateAndSave(shNow.toLocalDate());
        } catch (Exception e) {
            System.err.println("[TickForge] Auto daily review save failed: " + e.getMessage());
        }
    }

    private String buildMarkdown(LocalDate date) {
        String dateStr = date.toString();
        StringBuilder sb = new StringBuilder();
        ZonedDateTime shNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));

        sb.append("# TickForge 每日交易复盘日报（").append(dateStr).append("）\n\n");
        sb.append("> 生成时间：").append(shNow.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append(" ｜ 报告类型：模拟盘每日复盘\n\n");

        // 一、账户概览
        TradingRuntimeService.AccountSummary acc = runtime.accountSummary(defaultAccountId);
        sb.append("## 一、账户资产概览\n\n");
        sb.append("- 总资产（折 CNY）：**¥ ").append(money(acc.totalEquityCny())).append("**\n");
        sb.append("- 可用资金（折 CNY）：¥ ").append(money(acc.totalAvailableCny())).append("\n\n");
        sb.append("| 币种 | 可用余额 | 冻结资金 | 兑 CNY 汇率 |\n| --- | ---: | ---: | ---: |\n");
        for (var b : acc.balances()) {
            BigDecimal fx = fxRateService.toCnyRate(b.currency());
            sb.append("| ").append(b.currency()).append(" | ").append(money(b.available())).append(" | ")
                    .append(money(b.frozen())).append(" | ").append(fx.stripTrailingZeros().toPlainString()).append(" |\n");
        }
        sb.append("\n");

        // 二、当日成交
        List<Map<String, Object>> dayTrades = jdbc.queryForList(
                "SELECT * FROM trade_execution WHERE substr(executed_at,1,10)=? ORDER BY trade_id ASC", dateStr);
        BigDecimal buyAmt = BigDecimal.ZERO;
        BigDecimal sellAmt = BigDecimal.ZERO;
        long buyCount = 0;
        long sellCount = 0;
        for (Map<String, Object> t : dayTrades) {
            BigDecimal amt = new BigDecimal(String.valueOf(t.get("price")))
                    .multiply(BigDecimal.valueOf(((Number) t.get("qty")).longValue()));
            // 正 ID 为用户单，负 ID 为做市对手单
            long buyId = ((Number) t.get("buy_order_id")).longValue();
            long sellId = ((Number) t.get("sell_order_id")).longValue();
            if (buyId > 0) { buyCount++; buyAmt = buyAmt.add(amt); }
            if (sellId > 0) { sellCount++; sellAmt = sellAmt.add(amt); }
        }
        sb.append("## 二、当日模拟成交概况\n\n");
        sb.append("- 当日总成交笔数：").append(dayTrades.size()).append(" 笔（用户买入方向 ").append(buyCount)
                .append(" 笔，用户卖出方向 ").append(sellCount).append(" 笔）\n");
        sb.append("- 用户买入成交额合计：").append(money(buyAmt)).append("\n");
        sb.append("- 用户卖出成交额合计：").append(money(sellAmt)).append("\n\n");
        if (!dayTrades.isEmpty()) {
            sb.append("| 时间 | 标的 | 成交价 | 数量 | 成交额 | 买/卖方费用 |\n| --- | --- | ---: | ---: | ---: | ---: |\n");
            int limit = Math.min(dayTrades.size(), 20);
            for (int i = dayTrades.size() - limit; i < dayTrades.size(); i++) {
                Map<String, Object> t = dayTrades.get(i);
                BigDecimal price = new BigDecimal(String.valueOf(t.get("price")));
                long qty = ((Number) t.get("qty")).longValue();
                String timeStr = String.valueOf(t.get("executed_at"));
                sb.append("| ").append(timeStr.length() >= 19 ? timeStr.substring(11) : timeStr).append(" | ")
                        .append(t.get("symbol")).append(" | ").append(price.stripTrailingZeros().toPlainString())
                        .append(" | ").append(qty).append(" | ").append(money(price.multiply(BigDecimal.valueOf(qty))))
                        .append(" | ").append(t.get("fee_buyer")).append(" / ").append(t.get("fee_seller")).append(" |\n");
            }
            sb.append("\n");
        }

        // 三、持仓
        sb.append("## 三、当前持仓与浮动盈亏\n\n");
        if (acc.positions().isEmpty()) {
            sb.append("当前无持仓。\n\n");
        } else {
            sb.append("| 标的 | 名称 | 总持仓/可卖 | 成本均价 | 最新价 | 浮动盈亏 | 市值 | 币种 |\n| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |\n");
            for (var p : acc.positions()) {
                sb.append("| ").append(p.symbol()).append(" | ").append(p.name()).append(" | ")
                        .append(p.totalQty()).append("/").append(p.availableQty()).append(" | ")
                        .append(num(p.avgCost())).append(" | ").append(num(p.lastPrice())).append(" | ")
                        .append(money(p.unrealizedPnl())).append(" | ").append(money(p.marketValue()))
                        .append(" | ").append(p.currency()).append(" |\n");
            }
            sb.append("\n");
        }

        // 四、自选行情与异动
        sb.append("## 四、自选股收盘/最新表现与异动\n\n");
        List<String> watch = new ArrayList<>(catalog.watchlistSymbols());
        List<QuoteHub.QuoteView> watchQuotes = new ArrayList<>();
        for (String s : watch) {
            QuoteHub.QuoteView q = quoteHub.getQuote(s);
            if (q != null) watchQuotes.add(q);
        }
        watchQuotes.sort(Comparator.comparing(QuoteHub.QuoteView::changePct).reversed());
        List<String> movers = new ArrayList<>();
        if (watchQuotes.isEmpty()) {
            sb.append("自选股暂无实时行情快照。\n\n");
        } else {
            sb.append("| 标的 | 名称 | 最新价 | 涨跌幅 | 来源 |\n| --- | --- | ---: | ---: | --- |\n");
            for (var q : watchQuotes) {
                sb.append("| ").append(q.symbol()).append(" | ").append(q.name()).append(" | ")
                        .append(q.last().toPlainString()).append(" | ").append(q.changePct().toPlainString()).append("% | ")
                        .append(q.source()).append(" |\n");
                if (q.changePct().abs().compareTo(new BigDecimal("3")) >= 0) {
                    movers.add(q.name() + "(" + q.symbol() + ") " + (q.changePct().signum() > 0 ? "+" : "") + q.changePct() + "%");
                }
            }
            sb.append("\n");
        }
        sb.append("**当日涨跌超 ±3% 异动标的**：").append(movers.isEmpty() ? "无" : String.join("、", movers)).append("\n\n");

        // 五、市场状态
        sb.append("## 五、市场交易时段参考状态\n\n");
        for (Market m : Market.values()) {
            var sess = calendar.evaluateNow(m);
            sb.append("- ").append(m.name()).append("：").append(sess.status()).append(sess.open() ? "（交易中）" : "").append("\n");
        }
        sb.append("\n");

        // 六、错题本统计
        JournalModels.StatsResponse st = journalService.stats();
        List<JournalModels.Entry> todayNotes = journalService.listByDate(dateStr);
        sb.append("## 六、交易错题本与情绪归因\n\n");
        sb.append("- 累计错题记录：").append(st.totalEntries()).append(" 条；已完成标签标注：").append(st.taggedEntries())
                .append(" 条；已写复盘备注：").append(st.reviewedEntries()).append(" 条\n");
        sb.append("- 已闭合回合数：").append(st.closedCount()).append("；整体平仓胜率：")
                .append(st.overallWinRatePct() != null ? st.overallWinRatePct() + "%" : "--")
                .append("；累计平仓净盈亏：").append(money(st.totalRealizedPnl())).append("\n");
        sb.append("- 今日新增错题记录：").append(todayNotes.size()).append(" 条；待复盘亏损回合：")
                .append(st.losingRoundTrips().stream().filter(r -> r.reviewNote() == null || r.reviewNote().isBlank()).count())
                .append(" 个\n\n");

        if (!st.emotionStats().isEmpty()) {
            sb.append("| 情绪标签（开仓归因） | 记录数 | 平仓回合 | 胜率 | 累计盈亏 | 盈亏比 |\n| --- | ---: | ---: | ---: | ---: | ---: |\n");
            for (var es : st.emotionStats()) {
                sb.append("| ").append(es.tag()).append(" | ").append(es.entryCount()).append(" | ")
                        .append(es.closedCount()).append(" | ")
                        .append(es.winRatePct() != null ? es.winRatePct() + "%" : "--").append(" | ")
                        .append(money(es.totalPnl())).append(" | ")
                        .append(es.profitLossRatio() != null ? es.profitLossRatio().toPlainString() : "--").append(" |\n");
            }
            sb.append("\n");
        }

        if (!todayNotes.isEmpty()) {
            sb.append("### 今日错题记录摘要\n\n");
            for (var n : todayNotes) {
                sb.append("- **").append(n.direction()).append(" ").append(n.symbol()).append("** ")
                        .append(n.price().stripTrailingZeros().toPlainString()).append(" × ").append(n.qty())
                        .append(" ｜ 标签：").append(n.emotionTag() == null ? "未标记" : n.emotionTag())
                        .append(n.thesis() != null && !n.thesis().isBlank() ? " ｜ 逻辑：" + n.thesis() : "").append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 七、明日纪律检查清单\n\n");
        sb.append("- [ ] 是否严格执行了计划价位，未做盘中冲动追单？\n");
        sb.append("- [ ] 是否对超 ±3% 自选异动标的检查了消息面而非盲目跟单？\n");
        sb.append("- [ ] 是否清理了未写复盘备注的亏损错题？\n");
        sb.append("- [ ] 仓位集中度与多币种现金储备是否符合预期？\n");
        return sb.toString();
    }

    private String money(BigDecimal v) {
        return v == null ? "0.00" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private String num(BigDecimal v) {
        return v == null ? "0" : v.stripTrailingZeros().toPlainString();
    }
}
