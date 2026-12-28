package com.tickforge.matching.event;

public enum CommandType {
    SUBMIT_ORDER,
    CANCEL_ORDER,
    DAY_END_SETTLE,
    QUERY_SNAPSHOT,
    MM_QUOTE_SYNC,
    QUERY_LEDGER,
    RECOVER_BASELINE,
    REPLAY_WAL_AFTER
}
