CREATE TABLE IF NOT EXISTS instrument (
    symbol TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    market TEXT NOT NULL,
    currency TEXT NOT NULL,
    lot_size INTEGER NOT NULL DEFAULT 100,
    tick_scale INTEGER NOT NULL DEFAULT 4,
    t_plus INTEGER NOT NULL DEFAULT 1,
    liquidity_mode TEXT NOT NULL DEFAULT 'HYBRID_L1',
    in_watchlist INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT DEFAULT (datetime('now', 'localtime'))
);

CREATE TABLE IF NOT EXISTS account_balance (
    account_id TEXT NOT NULL DEFAULT 'default',
    currency TEXT NOT NULL,
    available TEXT NOT NULL DEFAULT '0',
    frozen TEXT NOT NULL DEFAULT '0',
    PRIMARY KEY (account_id, currency)
);

CREATE TABLE IF NOT EXISTS position (
    account_id TEXT NOT NULL DEFAULT 'default',
    symbol TEXT NOT NULL REFERENCES instrument(symbol),
    total_qty INTEGER NOT NULL DEFAULT 0,
    available_qty INTEGER NOT NULL DEFAULT 0,
    frozen_qty INTEGER NOT NULL DEFAULT 0,
    avg_cost TEXT NOT NULL DEFAULT '0',
    realized_pnl TEXT NOT NULL DEFAULT '0',
    PRIMARY KEY (account_id, symbol)
);

CREATE TABLE IF NOT EXISTS orders (
    order_id INTEGER PRIMARY KEY,
    account_id TEXT NOT NULL DEFAULT 'default',
    symbol TEXT NOT NULL REFERENCES instrument(symbol),
    side TEXT NOT NULL,
    order_type TEXT NOT NULL,
    price TEXT NOT NULL,
    qty INTEGER NOT NULL,
    filled_qty INTEGER NOT NULL DEFAULT 0,
    avg_fill_price TEXT NOT NULL DEFAULT '0',
    filled_amount TEXT NOT NULL DEFAULT '0',
    status TEXT NOT NULL,
    reject_reason TEXT,
    is_bot INTEGER NOT NULL DEFAULT 0,
    created_at TEXT DEFAULT (datetime('now', 'localtime')),
    updated_at TEXT DEFAULT (datetime('now', 'localtime'))
);

CREATE TABLE IF NOT EXISTS trade_execution (
    trade_id INTEGER PRIMARY KEY AUTOINCREMENT,
    exec_key TEXT,
    symbol TEXT NOT NULL,
    buy_order_id INTEGER NOT NULL,
    sell_order_id INTEGER NOT NULL,
    price TEXT NOT NULL,
    qty INTEGER NOT NULL,
    fee_buyer TEXT NOT NULL DEFAULT '0',
    fee_seller TEXT NOT NULL DEFAULT '0',
    executed_at TEXT DEFAULT (datetime('now', 'localtime'))
);

CREATE TABLE IF NOT EXISTS ohlcv_bar (
    symbol TEXT NOT NULL,
    interval TEXT NOT NULL,
    bar_time TEXT NOT NULL,
    open_price TEXT NOT NULL,
    high_price TEXT NOT NULL,
    low_price TEXT NOT NULL,
    close_price TEXT NOT NULL,
    volume INTEGER NOT NULL DEFAULT 0,
    source TEXT NOT NULL DEFAULT 'HISTORY',
    PRIMARY KEY (symbol, interval, bar_time)
);

CREATE TABLE IF NOT EXISTS fx_rate (
    pair TEXT PRIMARY KEY,
    rate TEXT NOT NULL,
    updated_at TEXT DEFAULT (datetime('now', 'localtime'))
);

CREATE TABLE IF NOT EXISTS backtest_run (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    strategy_name TEXT NOT NULL,
    symbol TEXT NOT NULL,
    interval TEXT NOT NULL DEFAULT '1d',
    start_date TEXT NOT NULL,
    end_date TEXT NOT NULL,
    params_json TEXT,
    initial_capital TEXT NOT NULL,
    final_equity TEXT NOT NULL,
    total_return_pct TEXT NOT NULL,
    max_drawdown_pct TEXT NOT NULL,
    sharpe_ratio TEXT,
    win_rate_pct TEXT,
    created_at TEXT DEFAULT (datetime('now', 'localtime'))
);

CREATE TABLE IF NOT EXISTS trade_journal (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    trade_id INTEGER,
    symbol TEXT NOT NULL,
    direction TEXT NOT NULL,
    price TEXT NOT NULL,
    qty INTEGER NOT NULL,
    trade_date TEXT NOT NULL,
    thesis TEXT,
    emotion_tag TEXT,
    review_note TEXT,
    created_at TEXT DEFAULT (datetime('now', 'localtime'))
);

CREATE TABLE IF NOT EXISTS backtest_result_detail (
    run_id INTEGER PRIMARY KEY REFERENCES backtest_run(id) ON DELETE CASCADE,
    summary_json TEXT NOT NULL,
    equity_json TEXT NOT NULL,
    trades_json TEXT NOT NULL,
    bars_json TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS runtime_meta (
    meta_key TEXT PRIMARY KEY,
    meta_value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS reservation_snapshot (
    order_id INTEGER PRIMARY KEY,
    account_id TEXT NOT NULL,
    currency TEXT NOT NULL,
    symbol TEXT NOT NULL,
    side TEXT NOT NULL,
    remaining_frozen_cash TEXT NOT NULL,
    remaining_frozen_qty INTEGER NOT NULL,
    cum_filled_amount TEXT NOT NULL,
    cum_filled_qty INTEGER NOT NULL,
    cum_fee_charged TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS resting_snapshot (
    order_id INTEGER PRIMARY KEY,
    account_id TEXT NOT NULL,
    symbol TEXT NOT NULL,
    side TEXT NOT NULL,
    order_type TEXT NOT NULL,
    price_fixed INTEGER NOT NULL,
    original_qty INTEGER NOT NULL,
    remaining_qty INTEGER NOT NULL,
    status TEXT NOT NULL,
    is_bot INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_orders_symbol_status ON orders(symbol, status);
CREATE INDEX IF NOT EXISTS idx_exec_symbol_time ON trade_execution(symbol, executed_at);
CREATE UNIQUE INDEX IF NOT EXISTS idx_exec_key ON trade_execution(exec_key);
