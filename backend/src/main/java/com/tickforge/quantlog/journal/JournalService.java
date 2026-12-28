package com.tickforge.quantlog.journal;

import com.tickforge.domain.Market;
import com.tickforge.domain.Side;
import com.tickforge.market.SymbolMapper;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.persistence.TradingRuntimeService;
import com.tickforge.quantlog.journal.JournalModels.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;

@Service
public class JournalService {

    private final JdbcTemplate jdbc;
    private final TradingRuntimeService runtime;
    private final Map<Market, MarketRule> ruleMap = new HashMap<>();
    private final String defaultAccountId;

    public JournalService(DataSource dataSource, TradingRuntimeService runtime, List<MarketRule> rules) {
        this(dataSource, runtime, rules, "default");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public JournalService(DataSource dataSource, TradingRuntimeService runtime, List<MarketRule> rules,
                          @org.springframework.beans.factory.annotation.Value("${tickforge.account.default-id:default}") String defaultAccountId) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.runtime = runtime;
        this.defaultAccountId = defaultAccountId == null || defaultAccountId.isBlank() ? "default" : defaultAccountId;
        for (MarketRule r : rules) ruleMap.put(r.market(), r);
    }

    public List<Entry> list(String symbol, String emotionTag, int limit) {
        List<Map<String, Object>> rows;
        int safeLimit = Math.min(1000, Math.max(1, limit));
        if (symbol != null && !symbol.isBlank() && emotionTag != null && !emotionTag.isBlank()) {
            rows = jdbc.queryForList("SELECT * FROM trade_journal WHERE UPPER(symbol)=? AND emotion_tag=? ORDER BY id DESC LIMIT ?",
                    symbol.toUpperCase(Locale.ROOT), emotionTag, safeLimit);
        } else if (symbol != null && !symbol.isBlank()) {
            rows = jdbc.queryForList("SELECT * FROM trade_journal WHERE UPPER(symbol)=? ORDER BY id DESC LIMIT ?",
                    symbol.toUpperCase(Locale.ROOT), safeLimit);
        } else if (emotionTag != null && !emotionTag.isBlank()) {
            rows = jdbc.queryForList("SELECT * FROM trade_journal WHERE emotion_tag=? ORDER BY id DESC LIMIT ?",
                    emotionTag, safeLimit);
        } else {
            rows = jdbc.queryForList("SELECT * FROM trade_journal ORDER BY id DESC LIMIT ?", safeLimit);
        }
        List<Entry> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(rowToEntry(r));
        return out;
    }

    public Entry create(EntryRequest req) {
        validateRequest(req);
        return runtime.executeOnDbWriter(() -> {
            org.springframework.jdbc.support.GeneratedKeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
            String sym = req.symbol().trim().toUpperCase(Locale.ROOT);
            jdbc.update(conn -> {
                java.sql.PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO trade_journal(trade_id, symbol, direction, price, qty, trade_date, thesis, emotion_tag, review_note)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """, java.sql.Statement.RETURN_GENERATED_KEYS);
                if (req.tradeId() != null) ps.setLong(1, req.tradeId()); else ps.setObject(1, null);
                ps.setString(2, sym);
                ps.setString(3, req.direction().toUpperCase(Locale.ROOT));
                ps.setString(4, req.price().toPlainString());
                ps.setLong(5, req.qty());
                ps.setString(6, req.tradeDate().trim());
                ps.setString(7, req.thesis());
                ps.setString(8, normalizeTag(req.emotionTag()));
                ps.setString(9, req.reviewNote());
                return ps;
            }, kh);
            long id = kh.getKey().longValue();
            return getById(id);
        });
    }

    public Entry update(long id, EntryRequest req) {
        return runtime.executeOnDbWriter(() -> {
            Entry old = getById(id);
            if (old == null) throw new IllegalArgumentException("错题本记录不存在: " + id);

            BigDecimal price = req.price() != null ? req.price() : old.price();
            Long qtyBox = req.qty() != null ? req.qty() : old.qty();
            long qty = qtyBox;
            String direction = req.direction() != null && !req.direction().isBlank()
                    ? req.direction().trim().toUpperCase(Locale.ROOT) : old.direction();
            String tradeDate = req.tradeDate() != null && !req.tradeDate().isBlank()
                    ? req.tradeDate().trim() : old.tradeDate();
            String thesis = req.thesis() != null ? req.thesis() : old.thesis();
            String reviewNote = req.reviewNote() != null ? req.reviewNote() : old.reviewNote();
            String tag = req.emotionTag() != null ? req.emotionTag() : old.emotionTag();

            if (price == null || price.signum() <= 0) throw new IllegalArgumentException("price 必须大于 0");
            if (qty <= 0) throw new IllegalArgumentException("qty 必须为正整数");
            if (!"BUY".equals(direction) && !"SELL".equals(direction)) {
                throw new IllegalArgumentException("direction 仅支持 BUY / SELL");
            }
            try {
                LocalDate.parse(tradeDate.substring(0, Math.min(10, tradeDate.length())));
            } catch (Exception e) {
                throw new IllegalArgumentException("tradeDate 格式非法，应为 YYYY-MM-DD");
            }

            jdbc.update("""
                    UPDATE trade_journal SET direction=?, thesis=?, emotion_tag=?, review_note=?,
                        price=?, qty=?, trade_date=?
                    WHERE id=?
                    """, direction, thesis, normalizeTag(tag), reviewNote,
                    price.toPlainString(), qty, tradeDate, id);
            return getById(id);
        });
    }

    public boolean delete(long id) {
        return runtime.executeOnDbWriter(() -> jdbc.update("DELETE FROM trade_journal WHERE id=?", id) > 0);
    }

    public Entry getById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM trade_journal WHERE id=?", id);
        return rows.isEmpty() ? null : rowToEntry(rows.getFirst());
    }

    /**
     * 把模拟盘成交同步进错题本：关联 orders 表识别当前账户买卖腿，按 (trade_id, direction) 去重，绝不产生 bot 单记录
     */
    public SyncResult syncSimulatedTrades(String accountId) {
        String acc = accountId == null || accountId.isBlank() ? defaultAccountId : accountId;
        return runtime.executeOnDbWriter(() -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT t.trade_id, t.symbol, t.price, t.qty, t.executed_at,
                           ob.account_id AS buy_account, os.account_id AS sell_account
                    FROM trade_execution t
                    LEFT JOIN orders ob ON ob.order_id = t.buy_order_id
                    LEFT JOIN orders os ON os.order_id = t.sell_order_id
                    ORDER BY t.trade_id ASC
                    """);
            int inserted = 0;
            int skipped = 0;
            for (Map<String, Object> r : rows) {
                long tradeId = ((Number) r.get("trade_id")).longValue();
                String sym = String.valueOf(r.get("symbol"));
                String execAt = String.valueOf(r.get("executed_at"));
                String price = String.valueOf(r.get("price"));
                long qty = ((Number) r.get("qty")).longValue();
                String buyAcc = r.get("buy_account") == null ? null : String.valueOf(r.get("buy_account"));
                String sellAcc = r.get("sell_account") == null ? null : String.valueOf(r.get("sell_account"));

                if (acc.equals(buyAcc)) {
                    if (insertSyncedIfAbsent(tradeId, sym, "BUY", price, qty, execAt)) inserted++;
                    else skipped++;
                }
                if (acc.equals(sellAcc)) {
                    if (insertSyncedIfAbsent(tradeId, sym, "SELL", price, qty, execAt)) inserted++;
                    else skipped++;
                }
            }
            return new SyncResult(inserted, skipped);
        });
    }

    private boolean insertSyncedIfAbsent(long tradeId, String symbol, String direction, String price, long qty, String tradeDate) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM trade_journal WHERE trade_id=? AND direction=?",
                Integer.class, tradeId, direction);
        if (exists != null && exists > 0) return false;
        jdbc.update("""
                INSERT INTO trade_journal(trade_id, symbol, direction, price, qty, trade_date, emotion_tag)
                VALUES (?,?,?,?,?,?, '未标记')
                """, tradeId, symbol, direction, price, qty, tradeDate);
        return true;
    }

    public StatsResponse stats() {
        List<Map<String, Object>> rawRows = jdbc.queryForList("SELECT * FROM trade_journal ORDER BY id ASC");
        List<Entry> entries = new ArrayList<>();
        for (Map<String, Object> r : rawRows) entries.add(rowToEntry(r));

        int tagged = 0;
        int reviewed = 0;
        for (Entry e : entries) {
            if (e.emotionTag() != null && !e.emotionTag().isBlank() && !"未标记".equals(e.emotionTag())) tagged++;
            if (e.reviewNote() != null && !e.reviewNote().isBlank()) reviewed++;
        }

        List<RoundTrip> closedTrips = pairRoundTrips(entries);
        closedTrips.sort(Comparator.comparing(RoundTrip::sellTime));

        List<RoundTrip> losing = closedTrips.stream()
                .filter(t -> t.pnl().signum() < 0)
                .sorted(Comparator.comparing(RoundTrip::pnl))
                .limit(50)
                .toList();

        // 按平仓回合开仓时的情绪标签归因（衡量“什么心态下的买入最容易赚钱/亏钱”）
        Map<String, List<RoundTrip>> byOpenTag = new LinkedHashMap<>();
        Map<String, Integer> entryCountByTag = new HashMap<>();
        for (Entry e : entries) {
            String tag = tagOf(e.emotionTag());
            entryCountByTag.merge(tag, 1, Integer::sum);
        }
        for (RoundTrip t : closedTrips) {
            String tag = tagOf(t.openEmotionTag());
            byOpenTag.computeIfAbsent(tag, k -> new ArrayList<>()).add(t);
        }

        List<EmotionStat> emotionStats = new ArrayList<>();
        List<String> allTags = new ArrayList<>(JournalModels.EMOTION_TAGS);
        for (String t : entryCountByTag.keySet()) if (!allTags.contains(t)) allTags.add(t);

        for (String tag : allTags) {
            int entryCount = entryCountByTag.getOrDefault(tag, 0);
            List<RoundTrip> trips = byOpenTag.getOrDefault(tag, List.of());
            if (entryCount == 0 && trips.isEmpty()) continue;
            emotionStats.add(buildEmotionStat(tag, entryCount, trips));
        }
        emotionStats.sort((a, b) -> {
            // 有平仓数据的排前面，按累计盈亏从低到高（最惨的错题心态排最显眼位置）
            if (a.closedCount() == 0 && b.closedCount() == 0) return b.entryCount() - a.entryCount();
            if (a.closedCount() == 0) return 1;
            if (b.closedCount() == 0) return -1;
            return a.totalPnl().compareTo(b.totalPnl());
        });

        BigDecimal totalPnl = closedTrips.stream().map(RoundTrip::pnl).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        long overallWins = closedTrips.stream().filter(t -> t.pnl().signum() > 0).count();
        BigDecimal overallWinRate = closedTrips.isEmpty() ? null
                : BigDecimal.valueOf(overallWins * 100.0 / closedTrips.size()).setScale(1, RoundingMode.HALF_UP);

        List<RoundTrip> recent = closedTrips.stream()
                .sorted(Comparator.comparing(RoundTrip::sellTime).reversed())
                .limit(80)
                .toList();

        return new StatsResponse(entries.size(), tagged, reviewed, closedTrips.size(), overallWinRate,
                totalPnl, allTags, emotionStats, losing, recent);
    }

    private EmotionStat buildEmotionStat(String tag, int entryCount, List<RoundTrip> trips) {
        int closed = trips.size();
        long wins = trips.stream().filter(t -> t.pnl().signum() > 0).count();
        BigDecimal total = trips.stream().map(RoundTrip::pnl).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal winRate = closed == 0 ? null
                : BigDecimal.valueOf(wins * 100.0 / closed).setScale(1, RoundingMode.HALF_UP);
        BigDecimal avgWin = wins > 0
                ? trips.stream().filter(t -> t.pnl().signum() > 0).map(RoundTrip::pnl).reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(wins), 6, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        long lossCount = closed - wins;
        BigDecimal lossAbs = lossCount > 0
                ? trips.stream().filter(t -> t.pnl().signum() < 0).map(RoundTrip::pnl).reduce(BigDecimal.ZERO, BigDecimal::add)
                .negate().divide(BigDecimal.valueOf(lossCount), 6, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal plRatio = (avgWin.signum() > 0 && lossAbs.signum() > 0)
                ? avgWin.divide(lossAbs, 4, RoundingMode.HALF_UP).setScale(2, RoundingMode.HALF_UP) : null;
        return new EmotionStat(tag, entryCount, closed, (int) wins, winRate, total, plRatio);
    }

    /**
     * 纯函数 FIFO 配对：按时间与 ID 顺序逐标的撮合买卖回合，用 MarketRule 估算双边费用。
     * 抽成包内可见方法供单测直接验证配对精度。
     */
    public List<RoundTrip> pairRoundTrips(List<Entry> entries) {
        Map<String, List<Entry>> bySymbol = new HashMap<>();
        for (Entry e : entries) {
            bySymbol.computeIfAbsent(e.symbol(), k -> new ArrayList<>()).add(e);
        }
        List<RoundTrip> result = new ArrayList<>();
        for (Map.Entry<String, List<Entry>> group : bySymbol.entrySet()) {
            List<Entry> list = group.getValue();
            list.sort(Comparator.comparing(Entry::tradeDate).thenComparingLong(Entry::id));
            Queue<Lot> buyLots = new ArrayDeque<>();
            MarketRule rule = ruleMap.get(SymbolMapper.inferMarket(group.getKey()));
            for (Entry e : list) {
                if ("BUY".equalsIgnoreCase(e.direction())) {
                    buyLots.offer(new Lot(e.qty(), e.price(), e));
                } else if ("SELL".equalsIgnoreCase(e.direction())) {
                    long remaining = e.qty();
                    while (remaining > 0 && !buyLots.isEmpty()) {
                        Lot head = buyLots.peek();
                        long q = Math.min(remaining, head.qty);
                        BigDecimal buyAmt = head.price.multiply(BigDecimal.valueOf(q));
                        BigDecimal sellAmt = e.price().multiply(BigDecimal.valueOf(q));
                        BigDecimal buyFee = rule != null ? rule.calculateFee(Side.BUY, buyAmt, q) : BigDecimal.ZERO;
                        BigDecimal sellFee = rule != null ? rule.calculateFee(Side.SELL, sellAmt, q) : BigDecimal.ZERO;
                        BigDecimal pnl = sellAmt.subtract(buyAmt).subtract(buyFee).subtract(sellFee)
                                .setScale(2, RoundingMode.HALF_UP);

                        result.add(new RoundTrip(
                                group.getKey(), head.entry.id(), e.id(),
                                head.entry.tradeDate(), e.tradeDate(), head.price, e.price(), q, pnl,
                                head.entry.emotionTag(), e.emotionTag(), head.entry.thesis(), head.entry.reviewNote()
                        ));
                        head.qty -= q;
                        remaining -= q;
                        if (head.qty == 0) buyLots.poll();
                    }
                }
            }
        }
        return result;
    }

    private static final class Lot {
        long qty;
        final BigDecimal price;
        final Entry entry;

        Lot(long qty, BigDecimal price, Entry entry) {
            this.qty = qty;
            this.price = price;
            this.entry = entry;
        }
    }

    public List<Entry> listByDate(String date) {
        List<Entry> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT * FROM trade_journal WHERE substr(trade_date,1,10)=? ORDER BY id ASC", date)) {
            out.add(rowToEntry(r));
        }
        return out;
    }

    private void validateRequest(EntryRequest req) {
        if (req.symbol() == null || req.symbol().isBlank()) throw new IllegalArgumentException("symbol 不能为空");
        SymbolMapper.inferMarket(req.symbol()); // 非法后缀直接抛异常
        if (!"BUY".equalsIgnoreCase(req.direction()) && !"SELL".equalsIgnoreCase(req.direction())) {
            throw new IllegalArgumentException("direction 仅支持 BUY / SELL");
        }
        if (req.price() == null || req.price().signum() <= 0) throw new IllegalArgumentException("price 必须大于 0");
        if (req.qty() == null || req.qty() <= 0) throw new IllegalArgumentException("qty 必须为正整数");
        if (req.tradeDate() == null || req.tradeDate().isBlank()) {
            throw new IllegalArgumentException("tradeDate 不能为空（格式 YYYY-MM-DD）");
        }
    }

    private String normalizeTag(String tag) {
        return tag == null || tag.isBlank() ? "未标记" : tag.trim();
    }

    private String tagOf(String tag) {
        return tag == null || tag.isBlank() ? "未标记" : tag;
    }

    private Entry rowToEntry(Map<String, Object> r) {
        return new Entry(
                ((Number) r.get("id")).longValue(),
                r.get("trade_id") == null ? null : ((Number) r.get("trade_id")).longValue(),
                String.valueOf(r.get("symbol")),
                String.valueOf(r.get("direction")),
                new BigDecimal(String.valueOf(r.get("price"))),
                ((Number) r.get("qty")).longValue(),
                String.valueOf(r.get("trade_date")),
                r.get("thesis") == null ? null : String.valueOf(r.get("thesis")),
                r.get("emotion_tag") == null ? null : String.valueOf(r.get("emotion_tag")),
                r.get("review_note") == null ? null : String.valueOf(r.get("review_note")),
                String.valueOf(r.get("created_at"))
        );
    }

    public String todayString() {
        return LocalDate.now().toString();
    }
}
