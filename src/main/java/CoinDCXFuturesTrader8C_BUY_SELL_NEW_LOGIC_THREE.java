import org.json.JSONArray;
import org.json.JSONObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// =============================================================================
// CoinDCX FUTURES BOT - MOMENTUM STRATEGY (MOMO v2 + MOMO V3)
//
//   MOMO V3 (MOMO_V3_ENABLED = true, default) - momentum candidate + trend pullback reclaim:
//     1. CANDIDATE: completed 1H candle change (close vs previous close) - top V3_TOP_N gainers with >= +V3_MIN_1H_CHANGE% = LONG
//        candidate, top V3_TOP_N losers with <= -V3_MIN_1H_CHANGE% = SHORT candidate. Valid V3_CANDIDATE_VALID_MS (4h) after the
//        1H candle closed, refreshed when it qualifies again. A coin is never a LONG and SHORT candidate at the same time.
//     2. COIN 4H TREND (completed 4H candles, min 200): LONG EMA50 > EMA200, SHORT EMA50 < EMA200, separation > V3_4H_NEUTRAL_PCT.
//     3. COIN 1H TREND (completed 1H candles): LONG EMA20 > EMA50 and close > EMA20, SHORT the mirror.
//     4. 15M PULLBACK + RECLAIM on the last COMPLETED 15M candle: LONG EMA10 > EMA20, low <= EMA10, close > EMA10, bullish,
//        close in the upper 50% of the range, body >= 40%, range <= 3 ATR, (close - EMA20) <= 1.5 ATR. SHORT the mirror.
//     5. EXECUTION: live price may be at most V3_MAX_ENTRY_DEV_PCT worse than the signal close; one entry per reclaim candle.
//     No BTC veto, no market-mood filter, no MACD / ADX in V3. Exit = the unchanged V5 exit (fixed SL/TP, break-even, trailing).
//   MOMO v2 (MOMO_V3_ENABLED = false) - the previous logic below, unchanged:
//
//   1. TOP MOVERS - rolling % change of every symbol on 15M / 1H / 4H / 24H (live price vs the price that long ago), OR condition:
//        LONG  candidate: in the top MOMO_TOP_N GAINERS of ANY timeframe (and that change >= +its minimum MOMO_CHANGE_xx)
//        SHORT candidate: in the top MOMO_TOP_N LOSERS  of ANY timeframe (and that change <= -its minimum)
//        one timeframe says LONG and another says SHORT -> no trade
//   2. ENTRY (closed 15M candles): EMA10 crossed EMA20 in the trade direction within the last MOMO_CROSS_LOOKBACK candles
//        and EMA10 is still on that side.
//   3. MARKET MOOD: SHORT mood = at least MOOD_BREADTH_PERCENT of the scanned symbols are down on 4H AND on 24H, and BTC is down on 24H;
//        LONG mood = the same upwards. SHORT mood -> LONG entries blocked, LONG mood -> SHORT entries blocked, otherwise both allowed.
//        BTC 4H guard: BTC moved >= MOOD_BTC_4H_BLOCK_PERCENT against the trade over the last 4H -> entry blocked.
//   EXIT (unchanged): fixed SL / TP (% of the actual average entry), break-even + profit lock and dynamic trailing per position,
//        portfolio V2 (hard target, breakeven, trailing floor, max loss, close-all) - see the switches below.
//   One open position per symbol, no automatic reversal, MAX_OPEN_POSITIONS respected.
//
//   Offline tests:  java -cp <classes>:<org.json jar> CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE --selftest
// =============================================================================
public class CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE {


    // =========================================================================
    // Execution mode  (false = PAPER. Switch to true only after paper results are good)
    // =========================================================================
    static final boolean LIVE_TRADING_ENABLED = true; // BLOCK SCORE entry is NEW: paper-test first, switch to true only after the paper results look right

    // =========================================================================
    // Fixed SL / TP (percent of the actual average entry price) -- initial values at entry
    // (reduced from 10 / 25)
    // =========================================================================
    static final double  FIXED_SL_PERCENT = 0.40;   // BLOCK V2 initial test value (V1 best was 9)
    static final double  FIXED_TP_PERCENT = 0.80;   // BLOCK V2 initial test value (V1 best was 7)

    // =========================================================================
    // Break-even + Profit Lock  (LIVE mode only)  -- SL only, TP is never changed by this feature
    // =========================================================================
    static final boolean BREAKEVEN_ENABLED = true;           // MASTER SWITCH: false = break-even / profit-lock OFF
    static final double  BREAKEVEN_TRIGGER_PERCENT = 0.50;    // favourable move (% of entry) that activates break-even
    static final double  PROFIT_LOCK_PERCENT       = 0.40;   // SL goes to entry +PROFIT_LOCK% (LONG) / entry -PROFIT_LOCK% (SHORT). 0 = exact break-even

    // =========================================================================
    // Dynamic trailing SL / TP  (LIVE mode only)
    // =========================================================================
    static final boolean TRAILING_ENABLED = true;            // MASTER SWITCH: false = fixed SL/TP only, no trailing
    static final double  TRAIL_ACTIVATION_PERCENT = 0.50;    // trailing starts after price moves this % in profit
    static final double  TRAIL_STEP_PERCENT       = 0.20;    // SL/TP are moved only when price advanced this % beyond the last trail point
    static final long    TRAIL_CHECK_INTERVAL_MS  = 1_000L; // how often open positions are checked for trailing
    static final int     TRAIL_UPDATE_MAX_RETRIES = 3;       // SL/TP replace attempts per update
    static final long    TRAIL_VERIFY_DELAY_MS    = 500;  // wait before reading the position back after an update
    static final long    TRAIL_RETRY_BACKOFF_MS   = 5_000L; // after a failed update, wait before trying again
    static final long    TRAIL_STATUS_LOG_MS      = 60_000L; // status log per position at most once per this interval
    static final double  TRAIL_ENTRY_MISMATCH_PCT = 0.3;     // saved state whose entry differs more than this from the exchange = old/other position
    static final String  TRADE_STATE_FILE = "trade_state_v4.json";

    // =========================================================================
    // PORTFOLIO MANAGEMENT V2  (LIVE and PAPER)                                              [NEW]
    //   All portfolio percentages are % of the BASIS = your CURRENT LOCKED MARGIN (no capital value needs to be configured):
    //     LOCKED MARGIN = sum over all open positions of |qty| * avgEntry / leverage   (read live from the exchange positions)
    //     e.g. locked margin INR 5000: 3% = INR 150, 4% = 200, 5% = 250  -> the targets scale automatically as positions open/close
    //   Leveraged notional is never used as a basis. PnL is in USDT internally; INR = USDT * USDT_INR_RATE.
    // =========================================================================
    static final boolean PORTFOLIO_PROFIT_TARGET_ENABLED = false;   // hard target: close ALL when NET portfolio profit >= target
    static final double  PORTFOLIO_PROFIT_TARGET_PERCENT = 20.0;     // 3.0 / 4.0 / 5.0 ...
    // (basis = current locked margin, computed live - there is no capital constant to set)
    static final long    PORTFOLIO_CHECK_INTERVAL_MS     = 5_000L;  // how often the portfolio is evaluated

    static final boolean PORTFOLIO_BREAKEVEN_ENABLED         = false;
    static final double  PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT = 5.0; // net profit (% of basis) that activates portfolio protection
    static final double  PORTFOLIO_BREAKEVEN_LOCK_PERCENT    = 3.0; // protected net profit floor (% of basis) once activated. 0 = true breakeven after costs

    static final boolean PORTFOLIO_TRAILING_ENABLED            = false;
    static final double  PORTFOLIO_TRAILING_ACTIVATION_PERCENT = 5.0;  // trailing starts when the peak net profit reaches this (% of basis)
    static final double  PORTFOLIO_TRAILING_GIVEBACK_PERCENT   = 20.0; // allowed giveback = this % OF THE PEAK profit: floor = max(lock, peak - peak*giveback)
    static final long    PORTFOLIO_TRAILING_CHECK_INTERVAL_MS  = 5_000L; // the portfolio pass runs every min(CHECK, TRAILING_CHECK) ms

    static final boolean PORTFOLIO_MAX_LOSS_ENABLED            = false;
    static final double  PORTFOLIO_MAX_LOSS_PERCENT            = 10.0;  // close ALL + pause entries when net loss reaches this (% of basis)
    static final int     PORTFOLIO_MAX_OPEN_POSITIONS          = 100;    // no new entry above this many open positions (<= 0 disables)

    static final long    PORTFOLIO_REENTRY_PAUSE_MS      = 0L; //30_000L;      // cooldown after a successful close-all
    static final long    PORTFOLIO_RISK_PAUSE_MS         = 15L * 60_000L; // entry pause after a PORTFOLIO_RISK_LIMIT exit
    static final double  PORTFOLIO_FEE_RATE_PERCENT      = 0.05;         // estimated taker fee per side (% of notional) - VERIFY your CoinDCX tier
    static final double  PORTFOLIO_FEE_GST_PERCENT       = 18.0;         // GST on fees (% of the fee) - set 0 if not applicable to you
    static final long    PORTFOLIO_CLOSE_RETRY_INTERVAL_MS   = 6_000L;   // min gap between two close requests for the same position
    static final long    PORTFOLIO_CLOSE_VERIFY_DELAY_MS     = 1_500L;   // wait before reading positions back after close requests
    static final long    PORTFOLIO_LIQUIDATION_LOOP_MAX_MS   = 600_000L; // a running liquidation is retried this long per cycle, then every cycle
    static final long    PORTFOLIO_STATUS_LOG_MS         = 60_000L;      // status log at most once per this interval
    static final String  PORTFOLIO_STATE_FILE            = "portfolio_state_v1.json";
    static final long    POSITIONS_CACHE_MS              = 1_000L;       // positions snapshot shared by the trailing + portfolio passes
    static final long    PRICE_CACHE_MS                  = 1_000L;       // live price shared by the trailing + portfolio passes


    // =========================================================================
    // API configuration (unchanged)
    // =========================================================================
    private static final String API_KEY    = System.getenv("DELTA_API_KEY");
    private static final String API_SECRET = System.getenv("DELTA_API_SECRET");
    private static final String BASE_URL       = "https://api.coindcx.com";
    private static final String PUBLIC_API_URL = "https://public.coindcx.com";

    private static final int MAX_ENTRY_PRICE_CHECKS = 20;
    private static final int ENTRY_CHECK_DELAY_MS    = 1000;

    private static final int  TPSL_MAX_RETRIES    = 3;
    private static final long TPSL_RETRY_DELAY_MS = 2000L;

    private static final int  CANCEL_MAX_RETRIES     = 3;
    private static final long CANCEL_RETRY_DELAY_MS  = 1000L;
    private static final long CANCEL_VERIFY_DELAY_MS = 1500L;

    private static final long TICK_CACHE_TTL_MS = 3_600_000L;

    private static final int MAX_OPEN_POSITIONS = 100;

    private static final int  POSITION_ID_MAX_RETRIES = 15;
    private static final long POSITION_ID_RETRY_DELAY_MS = 1500L;

    // =========================================================================
    // Capital configuration (unchanged except leverage)
    // =========================================================================
    private static final double FIXED_MARGIN = 1000.0;   // legacy sizing: notional INR value = FIXED_MARGIN
    private static final int    LEVERAGE     = 20;        // SL 9% x 3 = 27% of margin per stop
    static final double  USDT_INR_RATE       = 106.0;

    // =========================================================================
    // Time constants / candle alignment
    // =========================================================================
    static final long MIN_MS         = 60_000L;
    static final long FIVE_MIN_MS    = 5 * MIN_MS;
    static final long FIFTEEN_MIN_MS = 15 * MIN_MS;
    static final long HOUR_MS        = 60 * MIN_MS;
    static final long TWO_HOUR_MS    = 2 * HOUR_MS;
    static final long THREE_HOUR_MS  = 3 * HOUR_MS;
    static final long FOUR_HOUR_MS   = 4 * HOUR_MS;
    // 15M/1H/2H/3H/4H buckets are epoch(UTC)-aligned plus this offset. VERIFY the 3H candles against the CoinDCX chart;
    // the offset must stay a multiple of 15 minutes.
    static final long HTF_ALIGN_OFFSET_MS = 0L;

    // =========================================================================
    // MOMO v2 strategy
    // =========================================================================
    static final boolean MOMO_ENABLE_LONG  = true;
    static final boolean MOMO_ENABLE_SHORT = true;
    // minimum rolling % change per timeframe for a symbol to count as a mover (OR condition)
    static final double  MOMO_CHANGE_15M = 1.0;
    static final double  MOMO_CHANGE_1H  = 2.0;
    static final double  MOMO_CHANGE_4H  = 2.0;
    static final double  MOMO_CHANGE_24H = 2.0;
    // top movers (per timeframe)
    static final int     MOMO_TOP_N = 25;                     // top N gainers (LONG) / top N losers (SHORT) of each timeframe
    static final double  MOMO_MIN_SCANNED_FRACTION = 0.60;    // share of the symbol list that must have a fresh change before the ranking is used
    static final long    MOMO_RANK_FRESH_MS = 30 * 60_000L;   // a recorded change is used in the ranking / mood for this long (a full scan takes minutes)
    // market mood
    static final boolean MOOD_FILTER_ENABLED = true;
    static final double  MOOD_BREADTH_PERCENT = 60.0;         // share of symbols down (SHORT mood) / up (LONG mood) on 4H AND 24H
    static final String  MOOD_BTC_PAIR = "B-BTC_USDT";
    static final double  MOOD_BTC_4H_BLOCK_PERCENT = 0.0;     // e.g. 1.5 = BTC 4H moved 1.5% AGAINST the trade -> entry blocked. 0 = OFF (the 1H MACD filter covers this)
    // 15M EMA cross
    static final int     MOMO_EMA_FAST = 10;
    static final int     MOMO_EMA_SLOW = 20;
    static final int     MOMO_CROSS_LOOKBACK = 12;             // EMA10/EMA20 cross within the last this-many closed 15M candles (8 = 2 hours)
    // trend-quality filter (backtest: profit about doubled 26 Nov-20 Dec and higher 21-28 Dec)
    static final boolean MOMO_MACD_1H_FILTER_ENABLED = true;   // 1H MACD(12,26,9) histogram must point in the trade direction (LONG > 0, SHORT < 0)
    static final double  MOMO_MACD_1H_MIN_PCT = 0.0;           // minimum histogram in the trade direction, % of price
    static final boolean MOMO_ADX_15M_FILTER_ENABLED = true;   // 15M ADX(14) must be BELOW the max (trend not already exhausted)
    static final double  MOMO_ADX_15M_MAX = 30.0;              // ADX at or above this = no entry

    // =========================================================================
    // MOMO V3 strategy (momentum candidate + trend pullback reclaim)
    // =========================================================================
    // =========================================================================
    // SWING PULLBACK ENTRY (E6)  - SWING_ENABLED = true replaces MOMO v2 / V3
    //   on the last COMPLETED 1H candle (entry only in the first SWING_ENTRY_WINDOW_MS after it closed):
    //   4H bias : EMA50 > EMA200 AND Supertrend(10,3) green = LONG   (mirror = SHORT)
    //   1H trend: EMA9 > EMA21, Supertrend(10,3) green, ADX(14) > SWING_ADX_MIN
    //   1H pullback-reclaim: low <= EMA21, close > EMA9, bullish candle   (SHORT: high >= EMA21, close < EMA9, bearish)
    //   live price at most SWING_MAX_ENTRY_DEV_PCT worse than that 1H close. One entry per 1H candle.
    // =========================================================================
    // =========================================================================
    // BLOCK SCORE ENTRY  (BLOCK_ENABLED = true replaces SWING / MOMO v2 / V3)
    //   evaluated on the last COMPLETED 15M candle, entry only in the first BLK_ENTRY_WINDOW_MS after it closed
    //   DIRECTION (mandatory): 4H EMA50 > EMA200 AND Supertrend(10,3) green = LONG, mirror = SHORT, else no trade
    //   CONFIRMATION BLOCKS (each ON/OFF; entry when >= BLK_MIN_SCORE of the ENABLED blocks pass, *_REQUIRED = must pass):
    //     B1 1H trend      : 1H EMA9/21 + 1H Supertrend in the direction
    //     B2 1H ADX        : 1H ADX(14) > BLK_ADX_MIN
    //     B3 1H pullback   : last closed 1H candle low <= EMA21 and close beyond EMA9, candle in the direction
    //     B4 15M pullback  : 15M EMA10 vs EMA20 in the direction, candle touched EMA10 and closed beyond it, candle in the direction
    //     B5 top mover     : last completed 1H change in the top BLK_TOP_N gainers (LONG) / losers (SHORT), >= V3_MIN_1H_CHANGE %
    //     B6 15M EMA cross : 15M EMA10/20 crossed in the direction within the last 12 closed 15M candles, still on that side
    //     B7 1H MACD       : 1H MACD(12,26,9) histogram in the direction
    //     B8 RSI skip      : 15M RSI(14) < 70 for LONG / > 30 for SHORT
    //     B9 volume        : last closed 15M volume >= BLK_VOL_RATIO x average of the previous 20
    //   6M backtest (Jul-Dec 2026): all 9 blocks, score >= 7, SL 9 / TP 7 fixed = best (+INR 29k / 1000 notional per trade).
    //   B5 top mover only counts as ONE point (making it REQUIRED was the worst variant in the backtest).
    // =========================================================================
    static final boolean BLOCK_ENABLED = true;
    static final int     BLK_MIN_SCORE = 6;
    static final boolean BLK_B1_ON = true,  BLK_B1_REQUIRED = false;
    static final boolean BLK_B2_ON = true,  BLK_B2_REQUIRED = false;
    static final boolean BLK_B3_ON = true,  BLK_B3_REQUIRED = false;
    static final boolean BLK_B4_ON = true,  BLK_B4_REQUIRED = false;
    static final boolean BLK_B5_ON = true,  BLK_B5_REQUIRED = false;
    static final boolean BLK_B6_ON = true,  BLK_B6_REQUIRED = false;
    static final boolean BLK_B7_ON = true,  BLK_B7_REQUIRED = false;
    static final boolean BLK_B8_ON = true,  BLK_B8_REQUIRED = false;
    static final boolean BLK_B9_ON = true,  BLK_B9_REQUIRED = false;
    static final double  BLK_ADX_MIN = 20.0;
    static final int     BLK_TOP_N = 50;
    static final double  BLK_VOL_RATIO = 1.2;
    static final int     BLK_CROSS_LOOKBACK = 12;
    static final long    BLK_ENTRY_WINDOW_MS = 14 * 60_000L;   // after the 15M close (whole candle, so a slow scan still reaches every coin)
    static final boolean BLK_FAST_PREFILTER = true;            // 4H bias + 1H blocks from the cached 1H history BEFORE any 5M request
    static final double  BLK_MAX_ENTRY_DEV_PCT = 0.50;         // live price at most this % worse than the 15M close

    // =========================================================================
    // BLOCK SCORE V2  (BLK_V2_ENABLED = true replaces the V1 logic above; false = V1 exactly as before)
    //   1H  = direction : EMA9 > EMA21, Supertrend(10,3) green, ADX(14) > BLK2_1H_ADX_MIN  (mirror = SHORT), no 4H
    //   15M = setup     : 9 blocks on the last closed 15M candle, B1 + B4 + B9 mandatory, score >= BLK2_MIN_SCORE
    //     B1 EMA9>EMA21 | B2 ADX>18 | B3 EMA21 pullback | B4 EMA10 reclaim/reject | B5 1H top-50 mover
    //     B6 EMA10/20 cross within 4 candles | B7 MACD hist | B8 RSI 50-68 (SHORT 32-50) | B9 volume >= 1.2x avg20
    //   5M  = trigger   : last closed 5M candle: EMA9 crossed EMA21 on it, candle in the direction,
    //                     volume >= BLK2_5M_VOL_RATIO x avg20, close not more than BLK2_5M_MAX_EXT_PCT from EMA21
    //   entry within BLK2_ENTRY_WINDOW_MS after that 5M close, live price at most BLK2_MAX_DEV_PCT worse than its close
    // =========================================================================
    static final boolean BLK_V2_ENABLED        = true;
    static final int     BLK2_MIN_SCORE        = 6;
    static final boolean BLK2_B1_REQUIRED = true, BLK2_B4_REQUIRED = true, BLK2_B9_REQUIRED = true;
    static final double  BLK2_1H_ADX_MIN       = 18.0;
    static final double  BLK2_15M_ADX_MIN      = 18.0;
    static final int     BLK2_CROSS_LOOKBACK   = 4;
    static final double  BLK2_RSI_LONG_MIN = 50, BLK2_RSI_LONG_MAX = 68, BLK2_RSI_SHORT_MIN = 32, BLK2_RSI_SHORT_MAX = 50;
    static final double  BLK2_5M_VOL_RATIO     = 1.2;
    static final double  BLK2_5M_MAX_EXT_PCT   = 0.60;      // 5M close at most this % away from 5M EMA21 (no chasing)
    static final long    BLK2_ENTRY_WINDOW_MS  = 3 * 60_000L;
    static final double  BLK2_MAX_DEV_PCT      = 0.20;
    // V2 extra exits (LIVE + PAPER)
    static final boolean BLK2_TIME_EXIT_ENABLED  = true;
    static final long    BLK2_MAX_HOLD_MS        = 30 * 60_000L;
    static final boolean BLK2_EARLY_EXIT_ENABLED = true;    // close when the 5M EMA9/21 crosses against the position

    // =========================================================================
    // POSITION LIMIT with LONG / SHORT split  (false = only MAX_OPEN_POSITIONS applies, as before)
    //   true: never more than MAX_TOTAL_POSITIONS open, of them at most MAX_LONG_POSITIONS LONG and MAX_SHORT_POSITIONS SHORT.
    //   A full side only blocks new entries of THAT side. Counts come from the exchange (LIVE) or the paper trades (PAPER).
    // =========================================================================
    static final boolean POSITION_LIMIT_ENABLED = true;
    static final int     MAX_TOTAL_POSITIONS = 20;
    static final int     MAX_LONG_POSITIONS  = 10;
    static final int     MAX_SHORT_POSITIONS = 10;
    static final boolean SWING_ENABLED = false;           // replaced by BLOCK_ENABLED below
    static final double  SWING_ADX_MIN = 20.0;
    static final int     SWING_ST_PERIOD = 10;
    static final double  SWING_ST_MULT = 3.0;
    static final int     SWING_4H_MIN_CANDLES = 200;
    static final long    SWING_ENTRY_WINDOW_MS = 15 * 60_000L;
    static final double  SWING_MAX_ENTRY_DEV_PCT = 0.50;
    static final boolean MOMO_V3_ENABLED = false;              // true = V3 entry logic, false = MOMO v2 entry logic above
    static final int     V3_TOP_N = 50;                        // candidate pool: top N 1H gainers (LONG) / losers (SHORT)
    static final double  V3_MIN_1H_CHANGE = 1.0;               // completed 1H candle change (close vs previous close), %
    static final long    V3_CANDIDATE_VALID_MS = 4 * 60 * 60_000L;   // candidate validity after the qualifying 1H candle closed
    static final double  V3_4H_NEUTRAL_PCT = 0.50;             // |EMA50 - EMA200| / EMA200 at or below this = neutral -> no entry
    static final int     V3_4H_MIN_CANDLES = 200;              // completed 4H candles needed for EMA200 (else the coin is excluded)
    static final int     V3_HIST_1H = 1000;                    // 1H history kept per candidate coin (= 250 4H candles)
    static final double  V3_MIN_BODY_PCT = 40.0;               // reclaim candle body, % of its high-low range
    static final double  V3_CLOSE_IN_RANGE = 0.50;             // LONG close in the upper 50% / SHORT in the lower 50% of the range
    static final double  V3_MAX_EXT_ATR = 1.5;                 // signal close at most this many ATR beyond EMA20
    static final double  V3_MAX_RANGE_ATR = 3.0;               // reclaim candle range above this many ATR = abnormal -> reject
    static final double  V3_MAX_ENTRY_DEV_PCT = 0.30;          // live price at most this % worse than the signal close
    static final boolean V3_DEEP_PULLBACK = false;             // false = P1 (low touches EMA10), true = P2 (low reaches EMA20)

    // =========================================================================
    // Entry safety
    // =========================================================================
    static final int     VOLUME_AVG_BARS = 20;
    static final boolean ENTRY_LIQUIDITY_CHECK_ENABLED = true;
    static final double  ENTRY_MIN_AVG_5M_NOTIONAL_USDT = 300.0;   // avg 5M volume x price
    static final long    ENTRY_MAX_PRICE_AGE_MS = 120_000L;        // last trade older than this = stale / illiquid
    static final boolean ENTRY_SPREAD_CHECK_ENABLED = true;        // pre-order order-book check
    static final double  ENTRY_MAX_SPREAD_PCT = 0.20;
    static final double  ENTRY_MIN_BOOK_NOTIONAL_USDT = 200.0;
    static final boolean ENTRY_REQUIRE_SPREAD_DATA = false;        // true = no order when the order book cannot be read
    static final int     ORDERBOOK_DEPTH = 10;
    static final double  ENTRY_SPIKE_JUMP_PCT = 3.0;               // live price this % away from the last close = abnormal jump
    static final int     MAX_SIGNAL_ATTEMPTS_PER_1H = 6;      // order attempts per symbol + direction per EMA cross candle



    // =========================================================================
    // Data fetching
    // =========================================================================
    static final int  MAX_BARS_PER_CALL = 500;
    static final long MIN_REQUEST_GAP_MS = 200L;             // at most ~5 public requests per second (CoinDCX answers HTTP 429 above its limit)
    static final int  CANDLE_MAX_RETRIES = 3;                // candle request retries on HTTP 429 / 5xx / network error
    static final long CANDLE_RETRY_BACKOFF_MS = 2_000L;      // wait 2s, 4s between the retries
    static final long RATE_LIMIT_PAUSE_MS = 20_000L;         // after an HTTP 429 every public request waits this long (all requests share the limit)

    static final int HIST_5M       = 1200;   // 5M history kept per symbol (100h: the 1H MACD needs ~100 1H candles, 24H change 288, 15M EMA/ADX 180+). First load = 3 requests, then refreshed once per hour (incremental)
    static final int SCAN_FETCH_5M = 24;       // small request every minute for the newest 5M candles

    // =========================================================================
    // Timing / duplicate protection
    // =========================================================================
    static final long COOLDOWN_MS      = 2L * 60 * 1000L;
    static final long SCAN_STEP_MS     = 60_000L;
    static final long SCAN_DELAY_MS    = 5_000L;
    static final long PAPER_MAX_HOLD_MS = 24L * 60 * 60 * 1000L;

    static final boolean LOG_TRADES_CSV = true;
    static final boolean LOG_NO_TRADE_DETAIL = true;   // log full detail for symbols that passed stage 1 but not stage 2
    static final String  TRADE_LOG_FILE = "trade_log_v5.csv";   // v5 = extra analysis columns (entry snapshot + exit stats)
    static final String  PAPER_LOG_FILE = "paper_trade_log_v4.csv";

    private static final double LIMIT_ORDER_BUFFER_PCT = 0.0005;


    static class TradeInfo {
        boolean isLong;
        double entry, sl, tp;           // sl / tp = the levels the bot believes are currently on the exchange
        double initialSl, risk;
        double maxPrice, minPrice;      // highest / lowest price seen since entry
        long openedMs;
        String ctx = "";
        // ---- trailing state (persisted) ----
        boolean trailActive;            // activation level reached
        double trailRef;                // last price point SL/TP were trailed to (activation level until the first shift)
        long lastTrailMs;
        boolean beDone;                 // break-even / profit-lock already handled for this trade (persisted)
        double qty;                     // absolute position quantity (persisted; used for the portfolio realized-PnL estimate)
        String snap = "";               // entry-time analysis snapshot (CSV columns, persisted)
        // ---- runtime only (NOT persisted) ----
        long nextTrailTryMs;
        long lastStatusLogMs;
    }
    static class PaperTrade {
        boolean isLong;
        double qty;                     // simulated quantity (portfolio PnL in PAPER mode)
        double entry, sl, tp;
        long openedMs;
        String ctx = "";
    }
    private static final Map<String, TradeInfo> tradeState = new ConcurrentHashMap<>();
    static String tradeStateFile = TRADE_STATE_FILE;        // the self-tests redirect this so they can never touch the real state file
    static boolean selfTestMode = false;                    // true only inside --selftest (no CSV / state-file writes to the live files)
    private static final Map<String, PaperTrade> paperTrades = new ConcurrentHashMap<>();
    private static final Map<String, JSONObject> instrumentCache = new ConcurrentHashMap<>();
    private static long lastCacheUpdate = 0;
    private static final Map<String, Long> lastTradeTime = new ConcurrentHashMap<>();
    private static final Map<String, Long> lastSignalCandle = new ConcurrentHashMap<>();   // key pair|dir -> trigger candle that already produced an entry
    private static final Map<String, Integer> signalAttempts = new ConcurrentHashMap<>();  // key pair|dir|trigger candle -> order attempts

    private static final String[] COIN_SYMBOLS =    
{
    "ATOM","ZRX","BARD","ASTER","BAND","AKE","XAN","RLC","SNX","POLYX","OP","SUSHI","EGLD","TRUTH","G","NEAR","ZEN","ANKR","MTL","DYDX",
    "LPT","APE","WOO","KGEN","4","1000LUNC","CLO","RIVER","ID","POPCAT","BLUAI","SUN","ARB","APR","BLUR","1000PEPE","ON","SYN","CC","MMT",
    "ENJ","BRETT","NMR","MAV","UAI","JCT","PIEVERSE","HUMA","POWER","WET","XVG","FHE","NIGHT","XAU","CYBER","BREV","WAXP","MAGMA","BSV","TIA",
    "ORDI","XAG","1000000MOG","ACU","KMNO","SKR","MAVIA","ARPA","BZ","INX","MANTRA","DUSK","BSB","CHIP","OPG","SLX","ME","ARX","O","GRVT",
    "DOS","ZEREBRO","ALCH","KAS","ACH","SONIC","XVS","TRUMP","AUCTION","HYPER","1000RATS","1000FLOKI","ACE","MOVR","SHELL","XAI","WIF","AEVO","RED","BMT",
    "BIGTIME","SOLV","FORM","NIL","ENA","W","GAS","CAKE","REZ","TURBO","RENDER","AIOT","DOLO","COPPER","AWE","HOME","BULLA","0G","DOGS","ENS",
    "MELANIA","ERA","FLUX","VVV","LAYER","M","PROVE","1MBABYDOGE","GRT","1INCH","HEMI","C98","SCR","MOODENG","SAFE","GMT","SANTOS","THE","INJ","ORCA",
    "KOMA","AVA","MOCA","VANA","USUAL","KAITO","ATH","ASR","SUI","ALPINE","B2","SWARMS","SKYAI","AGT","A","WLD","TAIKO","SQD","MYX","F",
    "VTHO","NEWT","OPN","CROSS","AIN","C","TA","SAGA","SLP","ESPORTS","MEW","LISTA","KITE","TREE","PLAY","MERL","NAORIS","IN","ALLO","CKB",
    "CARV","AIO","STX","XNY","USELESS","SAPIEN","LQTY","BTR","DIA","B","BTC","ARIA","TAKE","OPEN","SKY","HOLO","WCT","ETH","GRASS","Q",
    "GUA","TRX","XLM","XMR","KNC","COMP","DOGE","PENGU","LUMIA","LINEA","SOL","UNI","AVAX","GALA","BEL","LIT","AXS","YGG","HAEDAL","COTI",
    "CHR","HBAR","ROSE","ICNT","LDO","FET","UB","GMX","CFX","SOON","MEGA","SOPH","HYPE","UMA","ARKM","IDOL","SEI","RVN","ARK","OG",
    "ILV","BEAMX","PUMP","1000BONK","PYTH","FIDA","USTC","GOAT","TAC","ONG","JTO","ONDO","LSK","ALT","ZETA","RONIN","GLM","AXL","METIS","BOME",
    "ETHFI","TAO","NOT","CFG","NEIRO","CATI","CL","AIGENSYN","ACT","BILL","PRL","BAN","GENIUS","PHAROS","CTR","CHILLGUY","BTW","RAYSOL","CT","AIXBT",
    "BIO","HIVE","MET","DEXE","XTZ","TURTLE","CGPT","PHA","ALGO","H","S","AVAAI","ANIME","PROM","RAVE","TST","SPACE","MUBARAK","CRV","TUT",
    "TRB","BANANAS31","BR","WAL","PARTI","STO","PAXG","PIPPIN","BERA","BABY","JST","FLOCK","KSM","US","FIL","CYS","2Z","CETUS","STBL","BLESS",
    "FLUID","PNUT","FOGO","CAP","LIGHT","AKT","FRAX","MORPHO","EVAA","KAIA","AERO","MON","XRP","INIT","EUL","VIRTUAL","BROCCOLI714","SIREN","FIGHT","ETC",
    "BIRB","SKL","JELLYJELLY","LTC","CHZ","TRIA","GUN","MANA","AZTEC","KERNEL","BNB","SXT","DOOD","QTUM","IOST","VET","TOWNS","THETA","ZIL","XPL",
    "VELVET","TWT","ZEST","ZORA","TAG","AVNT","AR","DOT","XPIN","ADA","RUNE","ORDER","LINK","ONT","EDEN","MIRA","YB","ZEC","ENSO","ZBT",
    "CTSI","RECALL","BEAT","RSR","LAB","ESP","KAT","SENT","APT","ONE","HOT","BASED","PONS","MAGIC","ELSA","GTC","IOTX","ROBO","1000XEC","MARSCOIN",
    "CELO","PEOPLE","BCH","FLOW","DASH","IOTA","BAT","MINA","GRAM","LUNA2","SSV","POWR","JOE","STEEM","PENDLE","AAVE","NATGAS","ETHW","QNT","DYM",
    "TNSR","ZK","PIXEL","PORTAL","1000CAT","RARE","COW","DRIFT","DODOX","BNT","MANTA","MOVE","ZRO","JUP","SPX","STRK","IO","EIGEN","COAI","ZAMA",
    "AGLD","ARC","GPS","PLUME","BANK","DEEP","NXPC","CVC","LA","SPK","SAHARA","WLFI","SOMI","ZKC","HANA","LYN","AT","GWEI","EDGE","DATAIP",
    "CELR","MASK","JASMY","SPELL","T","FARTCOIN","GRIFFAIN","COOKIE","RE","NEO","YFI","SAND","SFP","OGN","1000SHIB","API3","ICP","ASTR","EDU","BICO",
    "SIGN","RIF","MEME","IMX","SUPER","BB","BANANA","HMSTR","HEI","PUNDIX","GIGGLE","FF","NOM","SYRUP","CLANKER","RESOLV","STABLE","ALICE","ZKP","RPL",
    "POL","USDC","IRYS","KAVA","1000SATS","TLM"
};

    // Optional liquid subset (edit freely). When USE_LIQUID_LIST = true only these symbols are traded.
    static final boolean USE_LIQUID_LIST = false;
    private static final Set<String> LIQUID_SYMBOLS = new HashSet<>(Arrays.asList(
        "BTC","ETH","SOL","XRP","DOGE","BNB","ADA","AVAX","LINK","DOT","LTC","BCH","TRX","ATOM",
        "NEAR","APT","ARB","OP","SUI","INJ","UNI","AAVE","FIL","ETC","XLM","HBAR","ICP","TIA","SEI",
        "WLD","ONDO","1000PEPE","1000SHIB","FET","RENDER","TAO","ENA","JUP","PENDLE","STX","IMX",
        "LDO","CRV","SAND","MANA","GALA","AXS","APE","ALGO","EGLD","THETA","VET","XMR","DASH","ZEC",
        "NEO","QTUM","XTZ","FLOW","KAS","TRUMP","WIF","1000BONK","HYPE","PUMP","FARTCOIN","PENGU",
        "WLFI","COMP","SNX","DYDX","GMX","1INCH","RUNE","POL","BERA","ORDI","PYTH","STRK","ZRO",
        "EIGEN","ETHFI","AEVO"));

    private static final Set<String> INTEGER_QTY_PAIRS = Stream.of(COIN_SYMBOLS)
            .flatMap(s -> Stream.of("B-" + s + "_USDT", s + "_USDT"))
            .collect(Collectors.toCollection(HashSet::new));

    private static final String[] COINS_TO_TRADE = Stream.of(COIN_SYMBOLS)
            .filter(s -> !USE_LIQUID_LIST || LIQUID_SYMBOLS.contains(s))
            .map(s -> "B-" + s + "_USDT")
            .toArray(String[]::new);

    private static long lastRequestAt = 0;

    // ---- hourly history cache: refreshed at most once per UTC hour, incrementally when possible ----
    private static final Map<String, Series5> histCache = new ConcurrentHashMap<>();

    private static final Map<String, Long> histHour = new ConcurrentHashMap<>();

    // =========================================================================
    // DYNAMIC TRAILING SL / TP  (LIVE)   [UNCHANGED]
    //   - the exchange is the source of truth for the CURRENT SL/TP (so manual edits are respected)
    //   - SL and TP are replaced in ONE create_tpsl call (never cancelled first -> position is never unprotected)
    //   - TP/SL attached to a position are exit-only by nature (they can only reduce/close that position)
    // =========================================================================
    private static long lastTrailPassMs = 0;

    // One positions snapshot shared by the trailing pass and the portfolio pass (max age in ms; 0 = always fetch).
    private static Map<String, JSONObject> posCache = null;

    private static long posCacheAt = 0;

    // Live price shared by the trailing pass and the portfolio pass (short TTL, so no duplicate price calls).
    private static final Map<String, double[]> priceCache = new ConcurrentHashMap<>();   // pair -> {price, fetchedAtMs}

    // =========================================================================
    // PORTFOLIO MANAGEMENT V2  (one combined portfolio: hard target, breakeven, trailing floor, max loss, close-all)
    //
    //   UNITS: everything is computed in USDT (the quote currency of price/PnL) and converted with USDT_INR_RATE only for
    //          INR display. Leveraged notional is NEVER used as a basis.
    //   NET PnL = unrealized gross PnL - estimated entry fees - estimated exit fees - funding + realized PnL of the cycle
    //   BASIS   = current LOCKED MARGIN = sum over open positions of |qty|*avg/leverage (live, no configured capital)
    //   Everything runs on the MAIN thread (cooperatively, between symbol evaluations): no second thread can send a conflicting
    //   order / close / SL-TP request.
    // =========================================================================
    static final String EXIT_HARD_TP    = "PORTFOLIO_HARD_TP";

    static final String EXIT_BREAKEVEN  = "PORTFOLIO_BREAKEVEN";

    static final String EXIT_TRAILING   = "PORTFOLIO_TRAILING_SL";

    static final String EXIT_RISK_LIMIT = "PORTFOLIO_RISK_LIMIT";

    static PortfolioParams PARAMS = new PortfolioParams();

    static PortfolioState pState = new PortfolioState();

    static String portfolioStateFile = PORTFOLIO_STATE_FILE;

    // ---- runtime (not persisted) ----
    private static long lastPortfolioCheckMs = 0, portfolioLastLogMs = 0, portfolioIncompleteLogMs = 0;

    private static boolean portfolioBusy = false;

    private static double portfolioDeployedMarginUsdt = 0;

    private static int portfolioOpenCount = 0;

    private static long portfolioSnapshotMs = 0;

    private static final Map<String, Long> closeRequestedAt = new HashMap<>();

    private static final Map<String, Integer> closeAttempts = new HashMap<>();

    // pair -> portfolio exit reason, for positions closed by a close-all (used to label the trade log)
    private static final Map<String, String> portfolioClosedPairs = new ConcurrentHashMap<>();

    static final PortfolioOps LIVE_OPS = new PortfolioOps() {
        public Map<String, PosRec> fetchOpen()      { return toRecs(getOpenPositionsMapCached(POSITIONS_CACHE_MS)); }
        public Map<String, PosRec> fetchOpenFresh() { invalidatePositionsCache(); return toRecs(getOpenPositionsMapCached(0)); }
        public double price(String pair)            { return getLivePrice(pair); }
        public boolean close(PosRec p, String why)  { boolean ok = closePosition(p.id); invalidatePositionsCache(); return ok; }
        public void sleep(long ms)                  { sleepMs(ms); }
        public long now()                           { return System.currentTimeMillis(); }
        public void closedAccounting(Set<String> openPairs) { handleClosedTrades(openPairs, CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE::getLivePrice); }
        public boolean persist()                    { return true; }
    };

    static final PortfolioOps PAPER_OPS = new PortfolioOps() {
        private Map<String, PosRec> snap() {
            Map<String, PosRec> out = new LinkedHashMap<>();
            for (Map.Entry<String, PaperTrade> en : paperTrades.entrySet()) {
                PaperTrade t = en.getValue();
                if (t.qty <= 0) continue;
                PosRec r = new PosRec();
                r.pair = en.getKey(); r.id = en.getKey(); r.q = t.isLong ? t.qty : -t.qty; r.avg = t.entry; r.lev = LEVERAGE;
                out.put(r.pair, r);
            }
            return out;
        }
        public Map<String, PosRec> fetchOpen()      { return snap(); }
        public Map<String, PosRec> fetchOpenFresh() { return snap(); }
        public double price(String pair)            { return getLivePrice(pair); }
        public boolean close(PosRec p, String why) {
            double px = getLivePrice(p.pair);
            PaperTrade t = paperTrades.get(p.pair);
            if (t == null) return true;
            if (!(px > 0)) return false;
            logPaperClosed(p.pair, t, why, px);
            paperTrades.remove(p.pair);
            return true;
        }
        public void sleep(long ms)                  { }
        public long now()                           { return System.currentTimeMillis(); }
        public void closedAccounting(Set<String> openPairs) { }
        public boolean persist()                    { return false; }
    };

    // =========================================================================
    // Compact 5M series (arrays, so a long history for ~500 symbols stays small in memory)
    // =========================================================================
    static class Series5 {
        final int n;
        final long[] t;
        final double[] o, h, l, c, v;     // v = volume (-1 = not provided by the exchange)
        Series5(int n) {
            this.n = n;
            t = new long[n]; o = new double[n]; h = new double[n]; l = new double[n]; c = new double[n]; v = new double[n];
            Arrays.fill(v, -1);
        }
    }

    // =========================================================================
    // Higher-timeframe bars built from 5M candles
    // =========================================================================
    static class Bars {
        final long[] t;
        final double[] o, h, l, c;
        int n;
        Bars(int cap) { t = new long[cap]; o = new double[cap]; h = new double[cap]; l = new double[cap]; c = new double[cap]; }
    }

    // Supertrend colour per bar + the Supertrend LINE (lower band while GREEN, upper band while RED).
    static class StLine { boolean[] bull; double[] line; }

    // ---- order-book spread / depth (best effort: the endpoint format is verified on the first run) ----
    static class BookInfo { double bid, ask, bidNotional, askNotional; }

    static class Revalidation {
        String reason;      // null = still valid
        double price;
    }

    // =========================================================================
    // Fixed SL / TP from the ACTUAL average entry price
    // =========================================================================
    static class SlTp {
        boolean ok;
        double sl, tp, risk;
        String reason = "";
    }

    // =========================================================================
    // Dynamic trailing — pure calculation (no I/O, unit-tested in --selftest)   [UNCHANGED]
    // =========================================================================
    static class TrailStep {
        boolean active;          // trailing active after this evaluation
        boolean justActivated;   // activation level reached in this evaluation
        double  activationRef;   // trail reference right after activation (= activation price level)
        boolean move;            // true -> SL and TP should be moved to newSl / newTp
        double  shift;           // price distance both levels move by
        double  newSl, newTp, newRef;
        String  reason = "";
    }

    // =========================================================================
    // Break-even + Profit Lock — pure calculation (no I/O)   [UNCHANGED]
    // =========================================================================
    static class BeStep {
        boolean reached;         // trigger level reached by the favourable extreme
        boolean move;            // true -> SL should be moved to newSl (TP unchanged)
        double  trigger, lockSl, newSl;
        String  reason = "";
    }

    // =========================================================================
    // Quantity: precision, minimum quantity / notional validation
    // =========================================================================
    static class QtyResult {
        double qty;
        String reason = "";
    }

    // ---- all tunables in one object so the pure logic can be unit-tested with other values ----
    static class PortfolioParams {
        boolean targetEnabled = PORTFOLIO_PROFIT_TARGET_ENABLED;
        double  targetPct = PORTFOLIO_PROFIT_TARGET_PERCENT;
        boolean beEnabled = PORTFOLIO_BREAKEVEN_ENABLED;
        double  beTrigPct = PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT, beLockPct = PORTFOLIO_BREAKEVEN_LOCK_PERCENT;
        boolean trEnabled = PORTFOLIO_TRAILING_ENABLED;
        double  trActPct = PORTFOLIO_TRAILING_ACTIVATION_PERCENT, trGivebackPct = PORTFOLIO_TRAILING_GIVEBACK_PERCENT;
        boolean maxLossEnabled = PORTFOLIO_MAX_LOSS_ENABLED;
        double  maxLossPct = PORTFOLIO_MAX_LOSS_PERCENT;
        double  feeRatePct = PORTFOLIO_FEE_RATE_PERCENT, gstPct = PORTFOLIO_FEE_GST_PERCENT;
        double feeFactor() { return feeRatePct / 100.0 * (1.0 + gstPct / 100.0); }
        boolean anyEnabled() { return targetEnabled || beEnabled || trEnabled || maxLossEnabled; }
    }

    // ---- persisted cycle state ----
    static class PortfolioState {
        long   cycleId;
        long   cycleStartMs;            // 0 = no active cycle
        double peakNet;                 // highest NET portfolio PnL of the cycle (USDT)
        boolean beActive, trailActive, floorActive;
        double floor;                   // protected net profit floor (USDT) - never decreases within a cycle
        String floorSource = "";        // BREAKEVEN / TRAILING
        double realizedNet;             // estimated realized PnL (net of fees) of positions closed individually in this cycle
        boolean liquidating;
        String  liquidationReason = "";
        long    liquidationStartMs;
        int     liquidationRounds;
        double  liquidationNet;         // net PnL snapshot at the moment the exit fired
        long    reentryUntilMs, riskPauseUntilMs;
        String  lastExitReason = "";
        double  lastFinalPnl;
        long    lastCycleEndMs;
    }

    // ---- pure calculations (no I/O, unit-tested) ----
    static class PosView { String pair; double q, avg, px, lev, funding; }

    static class PortfolioMetrics {
        int n;
        double margin, gross, entryFees, exitFees, funding, realized, net, basis;
        double targetAmt, beTrigAmt, beLockAmt, trActAmt, maxLossAmt;
    }

    static class PortfolioDecision {
        String exitReason;                       // null = hold
        String detail = "";
        boolean stateChanged;
        final List<String> events = new ArrayList<>();
    }

    // =========================================================================
    // Exchange abstraction (LIVE and PAPER implement it; the self-tests use a scripted fake)
    // =========================================================================
    static class PosRec {
        String pair, id = "";
        double q, avg, lev;
        boolean open() { return Math.abs(q) > 0; }
    }

    interface PortfolioOps {
        Map<String, PosRec> fetchOpen();                 // may be a <=1.5s cached snapshot; null = API failure
        Map<String, PosRec> fetchOpenFresh();            // never cached; null = API failure
        double price(String pair);                       // <= 0 = unavailable
        boolean close(PosRec p, String reason);          // true = close request accepted
        void sleep(long ms);
        long now();
        void closedAccounting(Set<String> openPairs);    // bookkeeping of positions that closed on their own
        boolean persist();
    }

    static String fmtTime(long ms) { return Instant.ofEpochMilli(ms).toString(); }

    static long alignedStart(long ms, long bucketMs, long offsetMs) {
        return Math.floorDiv(ms - offsetMs, bucketMs) * bucketMs + offsetMs;
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    // =========================================================================
    // Candle helpers
    // =========================================================================
    // Assumes the candle "time" field is the candle OPEN time (seconds or ms).
    static long candleTimeMs(JSONObject c) {
        double t = c.optDouble("time", -1);
        if (t <= 0) return -1;
        long v = (long) t;
        return v < 100_000_000_000L ? v * 1000L : v;
    }

    static JSONArray dropLastIfForming(JSONArray arr) {
        if (arr == null || arr.length() < 2) return arr;
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length() - 1; i++) out.put(arr.getJSONObject(i));
        return out;
    }

    // Sorted oldest-first, duplicate timestamps removed. Null if input null or any candle lacks a timestamp.
    static JSONArray sortByTime(JSONArray src) {
        if (src == null) return null;
        List<JSONObject> l = new ArrayList<>();
        for (int i = 0; i < src.length(); i++) {
            JSONObject c = src.getJSONObject(i);
            if (candleTimeMs(c) < 0) return null;
            l.add(c);
        }
        l.sort(Comparator.comparingLong(CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE::candleTimeMs));
        JSONArray out = new JSONArray();
        long prev = -1;
        for (JSONObject c : l) {
            long t = candleTimeMs(c);
            if (t == prev) continue;
            out.put(c);
            prev = t;
        }
        return out;
    }

    static JSONArray fetchCandlesPaged(String pair, String res, int minsPerBar, int count) {
        long nowSec = Instant.now().getEpochSecond();
        if (count <= MAX_BARS_PER_CALL) {
            return getCandlestickRange(pair, res, nowSec - (long) minsPerBar * 60L * count, nowSec);
        }
        List<JSONObject> all = new ArrayList<>();
        long toSec = nowSec;
        int remaining = count;
        boolean first = true;
        while (remaining > 0) {
            int n = Math.min(MAX_BARS_PER_CALL, remaining);
            long fromSec = toSec - (long) minsPerBar * 60L * n;
            JSONArray part = getCandlestickRange(pair, res, fromSec, toSec);
            if (part == null) {
                if (first) return null;
                break;
            }
            for (int i = 0; i < part.length(); i++) all.add(part.getJSONObject(i));
            first = false;
            remaining -= n;
            toSec = fromSec - 1;
            if (part.length() == 0) break;
        }
        for (JSONObject c : all) {
            if (candleTimeMs(c) < 0) {
                System.err.println("  [ERROR] candle has no 'time' field — cannot merge pages for " + pair);
                return null;
            }
        }
        all.sort(Comparator.comparingLong(CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE::candleTimeMs));
        JSONArray out = new JSONArray();
        long prev = -1;
        for (JSONObject c : all) {
            long t = candleTimeMs(c);
            if (t == prev) continue;
            out.put(c);
            prev = t;
        }
        return out;
    }

    private static volatile long rateLimitedUntil = 0;   // set when CoinDCX answers HTTP 429

    private static synchronized void throttle() {
        long now = System.currentTimeMillis();
        if (now < rateLimitedUntil) {
            try { Thread.sleep(rateLimitedUntil - now); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            now = System.currentTimeMillis();
        }
        long wait = MIN_REQUEST_GAP_MS - (now - lastRequestAt);
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        lastRequestAt = System.currentTimeMillis();
    }

    private static JSONArray getCandlestickRange(String pair, String resolution, long from, long to) {
        String url = PUBLIC_API_URL + "/market_data/candlesticks"
                + "?pair=" + pair + "&from=" + from + "&to=" + to
                + "&resolution=" + resolution + "&pcode=f";
        String last = "";
        for (int attempt = 1; attempt <= CANDLE_MAX_RETRIES; attempt++) {
            try {
                throttle();
                HttpURLConnection conn = openGet(url);
                int code = conn.getResponseCode();
                if (code == 200) {
                    JSONObject r = new JSONObject(readStream(conn.getInputStream()));
                    if ("ok".equals(r.optString("s"))) return r.getJSONArray("data");
                    last = "s=" + r.optString("s");
                    break;                                   // valid answer without data (e.g. unknown pair) -> no retry
                }
                last = "HTTP " + code;
                if (code == 429) {                           // rate limit: pause ALL public requests, then retry
                    rateLimitedUntil = System.currentTimeMillis() + RATE_LIMIT_PAUSE_MS;
                    System.out.println("  [RATE-LIMIT] CoinDCX HTTP 429 on " + pair + " - pausing public requests for " + (RATE_LIMIT_PAUSE_MS / 1000) + "s");
                    continue;
                }
                if (code < 500) break;                       // only rate-limit / server errors are retried
            } catch (Exception e) {
                last = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            if (attempt < CANDLE_MAX_RETRIES) sleepMs(CANDLE_RETRY_BACKOFF_MS * attempt);
        }
        candleFailures.merge(last.startsWith("HTTP") ? last : last.startsWith("s=") ? last : "network", 1, Integer::sum);
        System.out.println("  [CANDLE] " + pair + "/" + resolution + " failed: " + last);
        return null;
    }
    static final Map<String, Integer> candleFailures = new ConcurrentHashMap<>();   // reason -> count, printed and reset every scan

    // Input must already be sorted + de-duplicated (sortByTime). Null if input null or a candle is malformed.
    static Series5 toSeries(JSONArray a) {
        if (a == null) return null;
        Series5 s = new Series5(a.length());
        for (int i = 0; i < s.n; i++) {
            JSONObject j = a.getJSONObject(i);
            long t = candleTimeMs(j);
            double o = j.optDouble("open", Double.NaN), h = j.optDouble("high", Double.NaN);
            double l = j.optDouble("low", Double.NaN), c = j.optDouble("close", Double.NaN);
            if (t < 0 || Double.isNaN(o) || Double.isNaN(h) || Double.isNaN(l) || Double.isNaN(c)) return null;
            s.t[i] = t; s.o[i] = o; s.h[i] = h; s.l[i] = l; s.c[i] = c;
            double vol = j.optDouble("volume", -1);
            s.v[i] = (Double.isNaN(vol) || vol < 0) ? -1 : vol;
        }
        return s;
    }

    // a = older data, b = newer data. Everything in a that is not older than b's first candle is replaced by b.
    static Series5 mergeSeries(Series5 a, Series5 b) {
        if (a == null || a.n == 0) return b;
        if (b == null || b.n == 0) return a;
        int cut = a.n;
        while (cut > 0 && a.t[cut - 1] >= b.t[0]) cut--;
        Series5 r = new Series5(cut + b.n);
        System.arraycopy(a.t, 0, r.t, 0, cut); System.arraycopy(b.t, 0, r.t, cut, b.n);
        System.arraycopy(a.o, 0, r.o, 0, cut); System.arraycopy(b.o, 0, r.o, cut, b.n);
        System.arraycopy(a.h, 0, r.h, 0, cut); System.arraycopy(b.h, 0, r.h, cut, b.n);
        System.arraycopy(a.l, 0, r.l, 0, cut); System.arraycopy(b.l, 0, r.l, cut, b.n);
        System.arraycopy(a.c, 0, r.c, 0, cut); System.arraycopy(b.c, 0, r.c, cut, b.n);
        System.arraycopy(a.v, 0, r.v, 0, cut); System.arraycopy(b.v, 0, r.v, cut, b.n);
        return r;
    }

    static Series5 trimSeries(Series5 s, int maxN) {
        if (s == null || s.n <= maxN) return s;
        int from = s.n - maxN;
        Series5 r = new Series5(maxN);
        System.arraycopy(s.t, from, r.t, 0, maxN);
        System.arraycopy(s.o, from, r.o, 0, maxN);
        System.arraycopy(s.h, from, r.h, 0, maxN);
        System.arraycopy(s.l, from, r.l, 0, maxN);
        System.arraycopy(s.c, from, r.c, 0, maxN);
        System.arraycopy(s.v, from, r.v, 0, maxN);
        return r;
    }

    private static Series5 getHistory(String pair, long nowMs) {
        long hour = alignedStart(nowMs, HOUR_MS, 0L);
        Series5 h = histCache.get(pair);
        Long fetched = histHour.get(pair);
        if (h != null && fetched != null && fetched == hour) return h;
        Series5 fresh = null;
        if (h != null && h.n > 0) {
            long need = (nowMs - h.t[h.n - 1]) / FIVE_MIN_MS + 3;
            if (need <= MAX_BARS_PER_CALL - 20) {
                Series5 inc = toSeries(sortByTime(fetchCandlesPaged(pair, "5", 5, (int) need)));
                if (inc != null && inc.n > 0) fresh = trimSeries(mergeSeries(h, inc), HIST_5M);
            }
        }
        if (fresh == null) fresh = toSeries(sortByTime(fetchCandlesPaged(pair, "5", 5, HIST_5M)));
        if (fresh == null || fresh.n == 0) return h;      // keep the old history; the validation below will reject gaps
        histCache.put(pair, fresh);
        histHour.put(pair, hour);
        return fresh;
    }

    // Cached history + a fresh small request. Null if the fresh request failed.
    private static Series5 getSeries(String pair, long nowMs) {
        Series5 hist = getHistory(pair, nowMs);
        Series5 recent = toSeries(sortByTime(fetchCandlesPaged(pair, "5", 5, SCAN_FETCH_5M)));
        if (recent == null || recent.n == 0) return null;
        return hist == null ? recent : mergeSeries(hist, recent);
    }

    // 5M series validation. Null if usable, otherwise "<code>: <reason>".
    static String validate5m(Series5 s, long nowMs) {
        if (s == null || s.n == 0) return "noData: no 5M candle data";
        long cur5 = alignedStart(nowMs, FIVE_MIN_MS, 0L);
        for (int i = 0; i < s.n; i++)
            if (s.t[i] % FIVE_MIN_MS != 0) return "misaligned: 5M candle at " + fmtTime(s.t[i]);
        long maxT = s.t[s.n - 1];
        if (maxT > cur5) return "future: newest 5M candle " + fmtTime(maxT) + " after current " + fmtTime(cur5);
        // CoinDCX sometimes does not return the forming 5M candle yet: the previous candle is fine,
        // because the live price supplies the developing close / high / low.
        if (maxT < cur5 - FIVE_MIN_MS) return "stale: newest 5M candle " + fmtTime(maxT) + " but forming 5M starts " + fmtTime(cur5);
        return null;
    }

    // COMPLETE buckets only (every 5M candle present), and only buckets that start before `beforeStart`
    // (= start of the developing bucket). These are history bars, never the decision candle.
    static Bars aggComplete(Series5 s, long bucketMs, long beforeStart) { return aggComplete(s, FIVE_MIN_MS, bucketMs, beforeStart); }
    // baseMs = length of the candles in `s` (5M)
    static Bars aggComplete(Series5 s, long baseMs, long bucketMs, long beforeStart) {
        if (baseMs <= 0 || bucketMs < baseMs || bucketMs % baseMs != 0) throw new IllegalArgumentException("bucket " + bucketMs + " ms is not a whole number of " + baseMs + " ms candles");
        int need = (int) (bucketMs / baseMs);
        Bars b = new Bars(s.n / need + 2);
        int i = 0;
        while (i < s.n) {
            long bs = alignedStart(s.t[i], bucketMs, HTF_ALIGN_OFFSET_MS);
            int j = i;
            double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
            while (j < s.n && alignedStart(s.t[j], bucketMs, HTF_ALIGN_OFFSET_MS) == bs) {
                hi = Math.max(hi, s.h[j]);
                lo = Math.min(lo, s.l[j]);
                j++;
            }
            if (j - i == need && s.t[i] == bs && bs < beforeStart) {
                b.t[b.n] = bs; b.o[b.n] = s.o[i]; b.h[b.n] = hi; b.l[b.n] = lo; b.c[b.n] = s.c[j - 1];
                b.n++;
            }
            i = j;
        }
        return b;
    }

    // ---- small closed-candle helpers ----
    static int closedEnd(Series5 s, long cur5) {
        int end = s.n;
        while (end > 0 && s.t[end - 1] >= cur5) end--;
        return end;
    }

    // EMA series (NaN before the first full period)
    static double[] emaSeries(double[] d, int period) {
        double[] e = new double[d.length];
        Arrays.fill(e, Double.NaN);
        if (d.length < period) return e;
        double k = 2.0 / (period + 1), v = 0;
        for (int i = 0; i < period; i++) v += d[i];
        v /= period;
        e[period - 1] = v;
        for (int i = period; i < d.length; i++) { v = d[i] * k + v * (1 - k); e[i] = v; }
        return e;
    }

    static StLine calcSupertrendLine(double[] hi, double[] lo, double[] cl, int period, double multiplier) {
        int n = cl.length;
        StLine r = new StLine();
        r.bull = new boolean[n];
        r.line = new double[n];
        if (n < period + 1) { Arrays.fill(r.bull, true); Arrays.fill(r.line, Double.NaN); return r; }
        double[] atrArr = calcATRSeries(hi, lo, cl, period);
        double[] upperBand = new double[n], lowerBand = new double[n];
        for (int i = period; i < n; i++) {
            double hl2 = (hi[i] + lo[i]) / 2.0;
            double basicUpper = hl2 + multiplier * atrArr[i];
            double basicLower = hl2 - multiplier * atrArr[i];
            if (i == period) {
                upperBand[i] = basicUpper; lowerBand[i] = basicLower;
            } else {
                upperBand[i] = (basicUpper < upperBand[i-1] || cl[i-1] > upperBand[i-1]) ? basicUpper : upperBand[i-1];
                lowerBand[i] = (basicLower > lowerBand[i-1] || cl[i-1] < lowerBand[i-1]) ? basicLower : lowerBand[i-1];
            }
            if (i == period) r.bull[i] = cl[i] > (hi[i] + lo[i]) / 2.0;
            else r.bull[i] = r.bull[i-1] ? cl[i] >= lowerBand[i] : cl[i] > upperBand[i];
            r.line[i] = r.bull[i] ? lowerBand[i] : upperBand[i];
        }
        for (int i = 0; i < period; i++) { r.bull[i] = r.bull[period]; r.line[i] = r.line[period]; }
        return r;
    }

    static double[] calcATRSeries(double[] hi, double[] lo, double[] cl, int period) {
        int n = hi.length;
        double[] atr = new double[n];
        if (n < 2) return atr;
        double[] tr = new double[n];
        tr[0] = hi[0] - lo[0];
        for (int i = 1; i < n; i++)
            tr[i] = Math.max(hi[i] - lo[i], Math.max(Math.abs(hi[i] - cl[i-1]), Math.abs(lo[i] - cl[i-1])));
        double sum = 0;
        for (int i = 0; i < period && i < n; i++) sum += tr[i];
        atr[period - 1] = sum / period;
        for (int i = period; i < n; i++) atr[i] = (atr[i-1] * (period - 1) + tr[i]) / period;
        for (int i = 0; i < period - 1; i++) atr[i] = atr[period - 1];
        return atr;
    }

    private static BigDecimal roundToTickBD(double price, double tick) {
        if (tick <= 0) return BigDecimal.valueOf(price);
        BigDecimal bdPrice = BigDecimal.valueOf(price);
        BigDecimal bdTick  = BigDecimal.valueOf(tick);
        BigDecimal multiples = bdPrice.divide(bdTick, 0, RoundingMode.HALF_UP);
        BigDecimal result = multiples.multiply(bdTick);
        return result.setScale(bdTick.scale(), RoundingMode.HALF_UP);
    }

    static double roundToTick(double price, double tick) {
        if (tick <= 0) return price;
        return roundToTickBD(price, tick).doubleValue();
    }

    // =========================================================================
    // Exchange plumbing (unchanged)
    // =========================================================================
    private static void initInstrumentCache() {
        try {
            long now = System.currentTimeMillis();
            if (now - lastCacheUpdate < TICK_CACHE_TTL_MS) return;
            instrumentCache.clear();
            System.out.println("Refreshing instrument cache...");
            JSONArray pairs = new JSONArray(publicGet(
                    BASE_URL + "/exchange/v1/derivatives/futures/data/active_instruments"));
            for (int i = 0; i < pairs.length(); i++) {
                String p = pairs.getString(i);
                try {
                    String raw = publicGet(
                            BASE_URL + "/exchange/v1/derivatives/futures/data/instrument?pair=" + p);
                    instrumentCache.put(p, new JSONObject(raw).getJSONObject("instrument"));
                } catch (Exception ignored) {}
            }
            lastCacheUpdate = now;
            System.out.println("Instruments cached: " + instrumentCache.size());
            if (!instrumentCache.isEmpty())
                System.out.println("Instrument fields (verify quantity_increment/min_quantity/min_notional exist): "
                        + instrumentCache.values().iterator().next().keySet());
        } catch (Exception e) {
            System.err.println("initInstrumentCache: " + e.getMessage());
        }
    }

    private static double getTickSize(String pair) {
        if (System.currentTimeMillis() - lastCacheUpdate > TICK_CACHE_TTL_MS) initInstrumentCache();
        JSONObject d = instrumentCache.get(pair);
        return d != null ? d.optDouble("price_increment", 0.0001) : 0.0001;
    }

    private static double getEntryPrice(String pair, String orderId) throws Exception {
        for (int i = 0; i < MAX_ENTRY_PRICE_CHECKS; i++) {
            TimeUnit.MILLISECONDS.sleep(ENTRY_CHECK_DELAY_MS);
            JSONObject pos = findPosition(pair);
            if (pos != null && pos.optDouble("avg_price", 0) > 0)
                return pos.getDouble("avg_price");
        }
        return 0;
    }

    private static JSONObject findPosition(String pair) throws Exception {
        JSONObject body = new JSONObject();
        body.put("timestamp", Instant.now().toEpochMilli());
        body.put("page", "1");
        body.put("size", "100");
        body.put("margin_currency_short_name", new String[]{"INR", "USDT"});
        String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/positions", body.toString());
        JSONArray arr = resp.startsWith("[") ? new JSONArray(resp) : new JSONArray().put(new JSONObject(resp));
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.getJSONObject(i);
            if (pair.equals(p.optString("pair"))) return p;
        }
        return null;
    }

    public static double getLastPrice(String pair) {
        try {
            throttle();
            HttpURLConnection conn = openGet(PUBLIC_API_URL + "/market_data/trade_history?pair=" + pair + "&limit=1");
            if (conn.getResponseCode() == 200) {
                String r = readStream(conn.getInputStream());
                return r.startsWith("[")
                        ? new JSONArray(r).getJSONObject(0).getDouble("p")
                        : new JSONObject(r).getDouble("p");
            }
        } catch (Exception e) {
            System.err.println("getLastPrice(" + pair + "): " + e.getMessage());
        }
        return 0;
    }

    public static JSONObject placeFuturesOrder(String side, String pair, double qty, int lev, String notif,
                                               String marginType, String marginCcy, double currentPrice) {
        try {
            double rawLimitPrice = "buy".equalsIgnoreCase(side)
                    ? currentPrice * (1 + LIMIT_ORDER_BUFFER_PCT)
                    : currentPrice * (1 - LIMIT_ORDER_BUFFER_PCT);
            double tick = getTickSize(pair);
            BigDecimal limitPriceBD = roundToTickBD(rawLimitPrice, tick);

            JSONObject order = new JSONObject();
            order.put("side",                       side.toLowerCase());
            order.put("pair",                       pair);
            order.put("order_type",                 "limit_order");
            order.put("price",                      limitPriceBD);
            order.put("total_quantity",             qty);
            order.put("leverage",                   lev);
            order.put("notification",               notif);
            order.put("time_in_force",              "good_till_cancel");
            order.put("hidden",                     false);
            order.put("post_only",                  false);
            order.put("position_margin_type",       marginType);
            order.put("margin_currency_short_name", marginCcy);
            JSONObject body = new JSONObject();
            body.put("timestamp", Instant.now().toEpochMilli());
            body.put("order", order);
            String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/orders/create", body.toString());
            return resp.startsWith("[") ? new JSONArray(resp).getJSONObject(0) : new JSONObject(resp);
        } catch (Exception e) {
            System.err.println("placeFuturesOrder: " + e.getMessage());
            return null;
        }
    }

    public static void setTpSl(String posId, double tp, double sl, String pair) {
        try {
            double tick = getTickSize(pair);
            BigDecimal rtp = roundToTickBD(tp, tick);
            BigDecimal rsl = roundToTickBD(sl, tick);
            JSONObject tpObj = new JSONObject();
            tpObj.put("stop_price",  rtp);
            tpObj.put("limit_price", rtp);
            tpObj.put("order_type",  "take_profit_market");
            JSONObject slObj = new JSONObject();
            slObj.put("stop_price",  rsl);
            slObj.put("limit_price", rsl);
            slObj.put("order_type",  "stop_market");
            JSONObject payload = new JSONObject();
            payload.put("timestamp",   Instant.now().toEpochMilli());
            payload.put("id",          posId);
            payload.put("take_profit", tpObj);
            payload.put("stop_loss",   slObj);
            String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/positions/create_tpsl", payload.toString());
            JSONObject r = new JSONObject(resp);
            System.out.println(r.has("err_code_dcx") ? "  TP/SL error: " + r : "  TP/SL set successfully!");
        } catch (Exception e) {
            System.err.println("setTpSl: " + e.getMessage());
        }
    }

    public static String getPositionId(String pair) {
        for (int attempt = 1; attempt <= POSITION_ID_MAX_RETRIES; attempt++) {
            try {
                JSONObject p = findPosition(pair);
                if (p != null && p.has("id")) return p.getString("id");
            } catch (Exception e) {
                System.err.println("getPositionId attempt " + attempt + ": " + e.getMessage());
            }
            sleepMs(POSITION_ID_RETRY_DELAY_MS);
        }
        return null;
    }

    // Returns null if the positions API call fails (so callers never mistake an API error for "no positions").
    private static Set<String> getActivePositions() {
        Set<String> active = new HashSet<>();
        try {
            JSONObject body = new JSONObject();
            body.put("timestamp", Instant.now().toEpochMilli());
            body.put("page", "1");
            body.put("size", "100");
            body.put("margin_currency_short_name", new String[]{"INR", "USDT"});
            String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/positions", body.toString());
            JSONArray arr = parsePositionsResponse(resp);
            System.out.println("=== Open Positions (" + arr.length() + ") ===");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p    = arr.getJSONObject(i);
                String    pair  = p.optString("pair", "");
                boolean isActive = isActivePosition(p);
                if (isActive) {
                    System.out.printf("  %s | qty=%.2f | entry=%.6f | TP=%.4f | SL=%.4f%n",
                            pair, p.optDouble("active_pos", 0), p.optDouble("avg_price", 0),
                            p.optDouble("take_profit_trigger", 0), p.optDouble("stop_loss_trigger", 0));
                    active.add(pair);
                }
            }
            return active;
        } catch (Exception e) {
            System.err.println("getActivePositions: " + e.getMessage());
            return null;
        }
    }

    private static HttpURLConnection openGet(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(10_000);
        c.setReadTimeout(10_000);
        return c;
    }

    private static String publicGet(String url) throws IOException {
        HttpURLConnection c = openGet(url);
        if (c.getResponseCode() == 200) return readStream(c.getInputStream());
        throw new IOException("HTTP " + c.getResponseCode() + " — " + url);
    }

    private static String authPost(String url, String json) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type",     "application/json");
        c.setRequestProperty("X-AUTH-APIKEY",    API_KEY);
        c.setRequestProperty("X-AUTH-SIGNATURE", sign(json));
        c.setConnectTimeout(10_000);
        c.setReadTimeout(10_000);
        c.setDoOutput(true);
        try (OutputStream os = c.getOutputStream()) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
        }
        InputStream is = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        return readStream(is);
    }

    private static String readStream(InputStream is) throws IOException {
        return new BufferedReader(new InputStreamReader(is)).lines().collect(Collectors.joining("\n"));
    }

    private static String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(API_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] b = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("HMAC sign failed", e);
        }
    }

    public static String generateHmacSHA256(String secret, String payload) {
        return sign(payload);
    }

    // ---- live price with the age of the last trade (age -1 = unknown) ----
    static double[] getLastTradeInfo(String pair) {
        try {
            throttle();
            HttpURLConnection conn = openGet(PUBLIC_API_URL + "/market_data/trade_history?pair=" + pair + "&limit=1");
            if (conn.getResponseCode() == 200) {
                String r = readStream(conn.getInputStream());
                JSONObject j = r.startsWith("[") ? new JSONArray(r).getJSONObject(0) : new JSONObject(r);
                double p = j.getDouble("p");
                double t = j.optDouble("T", j.optDouble("t", -1));
                long age = -1;
                if (t > 0) { long tm = (long) t; if (tm < 100_000_000_000L) tm *= 1000L; age = Math.max(0, System.currentTimeMillis() - tm); }
                return new double[]{p, age};
            }
        } catch (Exception e) {
            System.err.println("getLastTradeInfo(" + pair + "): " + e.getMessage());
        }
        return new double[]{0, -1};
    }

    static BookInfo parseBook(String body) {
        try {
            JSONObject j = new JSONObject(body);
            double[] bid = sideOf(j.opt("bids"), true), ask = sideOf(j.opt("asks"), false);
            if (bid == null || ask == null) return null;
            BookInfo b = new BookInfo();
            b.bid = bid[0]; b.bidNotional = bid[1]; b.ask = ask[0]; b.askNotional = ask[1];
            return b.bid > 0 && b.ask > 0 ? b : null;
        } catch (Exception e) { return null; }
    }

    // {best price, total notional} of one book side. Accepts {"price":"qty"} maps and [{price,quantity}] arrays.
    private static double[] sideOf(Object o, boolean bids) {
        double best = bids ? 0 : Double.MAX_VALUE, notional = 0;
        int cnt = 0;
        if (o instanceof JSONObject) {
            JSONObject m = (JSONObject) o;
            for (String k : m.keySet()) {
                double p = Double.parseDouble(k), q = m.optDouble(k, 0);
                best = bids ? Math.max(best, p) : Math.min(best, p);
                notional += p * q; cnt++;
            }
        } else if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length(); i++) {
                JSONObject x = a.getJSONObject(i);
                double p = x.optDouble("price", x.optDouble("p", 0)), q = x.optDouble("quantity", x.optDouble("q", 0));
                best = bids ? Math.max(best, p) : Math.min(best, p);
                notional += p * q; cnt++;
            }
        }
        return cnt == 0 ? null : new double[]{best, notional};
    }

    // null = book OK. Pure function (unit-tested).
    static String bookReason(BookInfo b, boolean isLong, double maxSpreadPct, double minNotional) {
        double mid = (b.bid + b.ask) / 2.0;
        double spread = (b.ask - b.bid) / mid * 100.0;
        if (b.ask < b.bid) return "crossed order book";
        if (spread > maxSpreadPct) return String.format("spread %.3f%% > %.3f%%", spread, maxSpreadPct);
        double side = isLong ? b.askNotional : b.bidNotional;
        if (side < minNotional) return String.format("thin book: %.1f USDT on the %s side < %.1f", side, isLong ? "ask" : "bid", minNotional);
        return null;
    }

    static final Map<String, BookInfo> lastBook = new ConcurrentHashMap<>();   // last order book read before an order (trade-log only)

    private static String marketSafetyReason(String pair, boolean isLong) {
        lastBook.remove(pair);
        if (!ENTRY_SPREAD_CHECK_ENABLED) return null;
        BookInfo b = null;
        try {
            b = parseBook(publicGet(PUBLIC_API_URL + "/market_data/v3/orderbook/" + pair + "-futures/" + ORDERBOOK_DEPTH));
        } catch (Exception e) {
            System.err.println("  [BOOK] " + pair + ": " + e.getMessage());
        }
        if (b == null) {
            if (ENTRY_REQUIRE_SPREAD_DATA) return "order book unavailable (ENTRY_REQUIRE_SPREAD_DATA=true)";
            System.out.println("  [BOOK] " + pair + " order book unavailable — spread check skipped");
            return null;
        }
        lastBook.put(pair, b);                               // kept for the trade-log execution columns
        return bookReason(b, isLong, ENTRY_MAX_SPREAD_PCT, ENTRY_MIN_BOOK_NOTIONAL_USDT);
    }

    // One entry per symbol+direction per signal candle (= the 5M trigger candle). Returns false if already signalled.
    // true when this symbol+direction already entered from this signal candle (peek only, does not register)
    static boolean isSignalRegistered(Map<String, Long> registry, String key, long candleOpen) {
        Long prev = registry.get(key);
        return prev != null && prev == candleOpen;
    }

    static boolean registerSignal(Map<String, Long> registry, String key, long candleOpen) {
        Long prev = registry.get(key);
        if (prev != null && prev == candleOpen) return false;
        registry.put(key, candleOpen);
        return true;
    }

    static SlTp computeFixedSlTp(boolean isLong, double entry, double tick) {
        SlTp r = new SlTp();
        if (entry <= 0 || Double.isNaN(entry)) { r.reason = "invalid entry price"; return r; }
        double slRaw = isLong ? entry * (1 - FIXED_SL_PERCENT / 100.0) : entry * (1 + FIXED_SL_PERCENT / 100.0);
        double tpRaw = isLong ? entry * (1 + FIXED_TP_PERCENT / 100.0) : entry * (1 - FIXED_TP_PERCENT / 100.0);
        double sl = roundToTick(slRaw, tick), tp = roundToTick(tpRaw, tick);
        if (isLong ? (sl >= entry || tp <= entry) : (sl <= entry || tp >= entry)) {
            r.reason = "SL/TP collapsed onto entry after tick rounding";
            return r;
        }
        r.ok = true; r.sl = sl; r.tp = tp; r.risk = Math.abs(entry - sl);
        return r;
    }

    // extreme = highest price since entry (LONG) / lowest price since entry (SHORT).
    // ref     = last trail point (only meaningful when active == true).
    // SL and TP are shifted by the SAME price difference, so the SL<->TP gap never changes; never backward.
    static TrailStep computeTrail(boolean isLong, double entry, double sl, double tp, double extreme,
                                  boolean active, double ref, double tick) {
        TrailStep r = new TrailStep();
        r.active = active; r.newSl = sl; r.newTp = tp; r.newRef = ref;
        if (!(entry > 0) || !(sl > 0) || !(tp > 0) || !(extreme > 0)) { r.reason = "invalid inputs"; return r; }
        double act = isLong ? entry * (1 + TRAIL_ACTIVATION_PERCENT / 100.0) : entry * (1 - TRAIL_ACTIVATION_PERCENT / 100.0);
        double tol = entry * 1e-9;
        if (!r.active) {
            boolean reached = isLong ? extreme >= act - tol : extreme <= act + tol;
            if (!reached) { r.reason = String.format("activation not reached (need %.6f, best %.6f)", act, extreme); return r; }
            r.active = true; r.justActivated = true; r.activationRef = act;
            ref = act; r.newRef = act;
        }
        double delta = isLong ? extreme - ref : ref - extreme;     // favourable distance beyond the last trail point
        if (delta < ref * TRAIL_STEP_PERCENT / 100.0 - tol) { r.reason = "step not reached"; return r; }
        double shift = tick > 0 ? Math.floor(delta / tick + 1e-9) * tick : delta;   // whole ticks only
        if (!(shift > 0)) { r.reason = "shift rounds to 0 ticks"; return r; }
        double newSl = roundToTick(isLong ? sl + shift : sl - shift, tick);
        double newTp = roundToTick(isLong ? tp + shift : tp - shift, tick);
        if (isLong ? (newSl <= sl || newTp <= tp) : (newSl >= sl || newTp >= tp)) { r.reason = "would not move in the favourable direction"; return r; }
        r.move = true; r.shift = shift; r.newSl = newSl; r.newTp = newTp;
        r.newRef = isLong ? ref + shift : ref - shift;
        r.reason = "step reached";
        return r;
    }

    // extreme = highest price since entry (LONG) / lowest price since entry (SHORT).
    // SL is only ever moved in the profitable direction (LONG: up, SHORT: down); never backwards.
    static BeStep computeBreakeven(boolean isLong, double entry, double sl, double extreme, double tick) {
        BeStep r = new BeStep();
        r.newSl = sl;
        if (!(entry > 0) || !(sl > 0) || !(extreme > 0)) { r.reason = "invalid inputs"; return r; }
        r.trigger = isLong ? entry * (1 + BREAKEVEN_TRIGGER_PERCENT / 100.0) : entry * (1 - BREAKEVEN_TRIGGER_PERCENT / 100.0);
        double lockRaw = isLong ? entry * (1 + PROFIT_LOCK_PERCENT / 100.0) : entry * (1 - PROFIT_LOCK_PERCENT / 100.0);
        r.lockSl = roundToTick(lockRaw, tick);
        double tol = entry * 1e-9;
        r.reached = isLong ? extreme >= r.trigger - tol : extreme <= r.trigger + tol;
        if (!r.reached) { r.reason = String.format("break-even trigger not reached (need %.6f, best %.6f)", r.trigger, extreme); return r; }
        boolean better = isLong ? r.lockSl > sl : r.lockSl < sl;
        if (!better || !priceDiffers(r.lockSl, sl, tick)) { r.reason = "SL already at or beyond the lock level"; return r; }
        r.move = true; r.newSl = r.lockSl; r.reason = "move SL to lock level";
        return r;
    }

    // true when two prices differ by more than half a tick (exchange values are compared with this)
    static boolean priceDiffers(double a, double b, double tick) {
        return Math.abs(a - b) > Math.max(tick * 0.5, 1e-12);
    }

    // =========================================================================
    // Portfolio profit target — pure calculation (no I/O, unit-tested in --selftest)   [NEW]
    // =========================================================================
    // signedQty: LONG positive, SHORT negative. Result in the quote currency (USDT).
    static double positionPnl(double signedQty, double avg, double px) { return (px - avg) * signedQty; }

    // isolated margin = notional / leverage (USDT, same unit as the PnL, so the % never mixes INR and USDT)
    static double positionMargin(double signedQty, double avg, double lev) { return lev > 0 ? Math.abs(signedQty) * avg / lev : 0; }

    static boolean portfolioTargetReached(double pnl, double margin, double targetPct) {
        return margin > 0 && pnl / margin * 100.0 >= targetPct - 1e-9;
    }

    // =========================================================================
    // Trade state persistence (survives restarts)
    // =========================================================================
    static JSONObject tradeToJson(TradeInfo t) {
        JSONObject j = new JSONObject();
        j.put("isLong", t.isLong);
        j.put("entry", t.entry);
        j.put("sl", t.sl);
        j.put("tp", t.tp);
        j.put("initialSl", t.initialSl);
        j.put("risk", t.risk);
        j.put("maxPrice", t.maxPrice);
        j.put("minPrice", t.minPrice);
        j.put("openedMs", t.openedMs);
        j.put("ctx", t.ctx == null ? "" : t.ctx);
        j.put("trailActive", t.trailActive);
        j.put("trailRef", t.trailRef);
        j.put("lastTrailMs", t.lastTrailMs);
        j.put("beDone", t.beDone);
        j.put("qty", t.qty);
        j.put("snap", t.snap == null ? "" : t.snap);
        return j;
    }

    static TradeInfo tradeFromJson(JSONObject j) {
        TradeInfo t = new TradeInfo();
        t.isLong = j.optBoolean("isLong", true);
        t.entry = j.optDouble("entry", 0);
        t.sl = j.optDouble("sl", 0);
        t.tp = j.optDouble("tp", 0);
        t.initialSl = j.optDouble("initialSl", t.sl);
        t.risk = j.optDouble("risk", 0);
        t.maxPrice = j.optDouble("maxPrice", t.entry);
        t.minPrice = j.optDouble("minPrice", t.entry);
        t.openedMs = j.optLong("openedMs", 0);
        t.ctx = j.optString("ctx", "");
        t.trailActive = j.optBoolean("trailActive", false);
        t.trailRef = j.optDouble("trailRef", 0);
        t.lastTrailMs = j.optLong("lastTrailMs", 0);
        t.beDone = j.optBoolean("beDone", false);
        t.qty = j.optDouble("qty", 0);
        t.snap = j.optString("snap", "");
        return t;
    }

    // Atomic write (temp file + rename) so a crash in the middle never leaves a half-written state file.
    private static synchronized void saveTradeState() {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, TradeInfo> en : tradeState.entrySet()) root.put(en.getKey(), tradeToJson(en.getValue()));
            File target = new File(tradeStateFile);
            File tmp = new File(tradeStateFile + ".tmp");
            Files.write(tmp.toPath(), root.toString(2).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicNotSupported) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.err.println("saveTradeState failed: " + e.getMessage());
        }
    }

    private static void loadTradeState() {
        File f = new File(tradeStateFile);
        if (!f.exists()) { System.out.println("[STATE] no saved trade state (" + tradeStateFile + ") — starting fresh"); return; }
        try {
            JSONObject root = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            for (String pair : root.keySet()) {
                TradeInfo t = tradeFromJson(root.getJSONObject(pair));
                if (t.entry > 0) tradeState.put(pair, t);
            }
            System.out.println("[STATE] restored " + tradeState.size() + " trade(s) from " + TRADE_STATE_FILE + ": " + tradeState.keySet());
        } catch (Exception e) {
            System.err.println("[STATE] could not read " + TRADE_STATE_FILE + " (" + e.getMessage()
                    + ") — backing it up; open positions will be rebuilt from the exchange");
            try { Files.move(f.toPath(), new File(TRADE_STATE_FILE + ".corrupt").toPath(), StandardCopyOption.REPLACE_EXISTING); }
            catch (Exception ignored) {}
        }
    }

    static QtyResult sizeQuantity(double rawQty, double price, boolean integerOnly, JSONObject inst) {
        QtyResult r = new QtyResult();
        double inc = inst == null ? 0 : inst.optDouble("quantity_increment", 0);
        double qty;
        if (inc > 0) {
            BigDecimal bi = BigDecimal.valueOf(inc);
            qty = BigDecimal.valueOf(rawQty).divide(bi, 0, RoundingMode.FLOOR).multiply(bi).doubleValue();
        } else {
            qty = integerOnly ? Math.floor(rawQty) : Math.floor(rawQty * 100) / 100.0;
        }
        double minQty = inst == null ? 0 : inst.optDouble("min_quantity", 0);
        double minNotional = inst == null ? 0 : inst.optDouble("min_notional", 0);
        double maxQty = inst == null ? 0 : inst.optDouble("max_quantity", 0);
        if (qty <= 0) r.reason = "quantity rounds to 0";
        else if (minQty > 0 && qty < minQty) r.reason = String.format("quantity %.6f below min quantity %.6f", qty, minQty);
        else if (minNotional > 0 && qty * price < minNotional) r.reason = String.format("notional %.4f below min notional %.4f", qty * price, minNotional);
        else if (maxQty > 0 && qty > maxQty) r.reason = String.format("quantity %.6f above max quantity %.6f", qty, maxQty);
        else r.qty = qty;
        return r;
    }

    static boolean isPartialFill(double requested, double filled) {
        return filled > 0 && filled < requested * 0.999;
    }

    static boolean isErrorResponse(String resp) {
        if (resp == null || resp.trim().isEmpty()) return true;
        String l = resp.toLowerCase();
        return l.contains("err_code_dcx") || l.contains("\"status\":\"error\"") || l.contains("\"code\":4")
                || l.contains("\"code\":5") || l.startsWith("<");
    }

    private static PortfolioOps currentOps() { return LIVE_TRADING_ENABLED ? LIVE_OPS : PAPER_OPS; }

    private static double newPositionMarginUsdt() { return FIXED_MARGIN / USDT_INR_RATE / LEVERAGE; }

    // snapshot-based portfolio gate (liquidation / cooldowns / position + margin limits). null = entries allowed.
    private static String portfolioBlockReason(int openCount) {
        return portfolioEntryBlockedReason(System.currentTimeMillis(), openCount, portfolioDeployedMarginUsdt, newPositionMarginUsdt());
    }

    private static void runCycle() {
        Set<String> active;
        if (LIVE_TRADING_ENABLED) {
            active = getActivePositions();
            if (active == null) {
                System.err.println("Positions API failed — skipping this cycle (no entries, no cleanup).");
                return;
            }
            System.out.println("Active positions: " + active);
            handleClosedTrades(active);
            runTrailingPass();
        } else {
            active = new HashSet<>();
            updatePaperTrades();
        }
        runPortfolioProfitCheck();              // portfolio V2: target / breakeven / trailing floor / max loss / close-all (does nothing when all OFF)
        if (portfolioLiquidating()) {
            System.out.println("Portfolio liquidation in progress — no new entries; retrying until the exchange confirms all positions closed.");
            drainLiquidation(currentOps());
            if (LIVE_TRADING_ENABLED) ensureTpSlForOpenPositions();
            return;
        }

        String gate = portfolioBlockReason(active.size() + paperTrades.size());
        if (gate != null) {
            System.out.println("Portfolio gate — no new entries this cycle: " + gate);
        } else if (active.size() + paperTrades.size() >= MAX_OPEN_POSITIONS) {
            System.out.println("MAX_OPEN_POSITIONS reached — skipping entries.");
        } else {
            runEntryScan(active);
        }
        if (LIVE_TRADING_ENABLED) ensureTpSlForOpenPositions();  // ALWAYS runs — protection never depends on entry filters
    }

    private static void reject(Map<String, Integer> counts, String reason) { counts.merge(reason, 1, Integer::sum); }

    // true = an entry (live order / paper trade) was really opened
    private static boolean handleSignal(String pair, boolean isLong, String ctx, Set<String> active) {
        if (LIVE_TRADING_ENABLED) {
            return executeEntry(pair, isLong, ctx, active);   // runs the immediate pre-order revalidation itself
        }
        Revalidation rv = revalidateBeforeOrder(pair, isLong);
        if (rv.reason != null) {
            System.out.println("SIGNAL CANCELLED - " + pair + " [" + (isLong ? "LONG" : "SHORT") + "] - " + rv.reason);
            return false;
        }
        paperEntry(pair, isLong, rv.price, ctx);
        return paperTrades.containsKey(pair);
    }

    // =========================================================================
    // PAPER trading: simulated entry at the signal price, SL/TP resolved from 1M candles (fixed SL/TP, no trailing)
    // =========================================================================
    private static void paperEntry(String pair, boolean isLong, double price, String ctx) {
        SlTp s = computeFixedSlTp(isLong, price, getTickSize(pair));
        if (!s.ok) { System.out.println("[PAPER] SKIP - " + pair + " - " + s.reason); return; }
        QtyResult pq = sizeQuantity(FIXED_MARGIN / (price * USDT_INR_RATE), price, INTEGER_QTY_PAIRS.contains(pair), instrumentCache.get(pair));
        if (pq.qty <= 0) { System.out.println("[PAPER] SKIP - " + pair + " - " + pq.reason); return; }
        PaperTrade p = new PaperTrade();
        p.qty = pq.qty;
        p.isLong = isLong; p.entry = price; p.sl = s.sl; p.tp = s.tp;
        p.openedMs = System.currentTimeMillis(); p.ctx = ctx;
        paperTrades.put(pair, p);
        lastTradeTime.put(pair, p.openedMs);
        System.out.printf("[PAPER-ENTRY] %s %s entry=%.6f SL=%.6f TP=%.6f (no real order sent)%n", pair, isLong ? "LONG" : "SHORT", price, s.sl, s.tp);
    }

    private static void updatePaperTrades() {
        if (paperTrades.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<String, PaperTrade>> it = paperTrades.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, PaperTrade> en = it.next();
            String pair = en.getKey();
            PaperTrade p = en.getValue();
            try {
                long firstFullMin = (p.openedMs / MIN_MS + 1) * MIN_MS;        // first 1M candle that opens after the entry
                int minutes = (int) Math.max(3, (now - firstFullMin) / MIN_MS + 3);
                JSONArray closed = dropLastIfForming(sortByTime(fetchCandlesPaged(pair, "1", 1, minutes)));
                String result = null;
                double exitPx = 0;
                for (int i = 0; closed != null && i < closed.length(); i++) {
                    JSONObject c = closed.getJSONObject(i);
                    if (candleTimeMs(c) < firstFullMin) continue;
                    double hi = c.getDouble("high"), lo = c.getDouble("low");
                    boolean slHit = p.isLong ? lo <= p.sl : hi >= p.sl;
                    boolean tpHit = p.isLong ? hi >= p.tp : lo <= p.tp;
                    if (slHit) { result = "SL"; exitPx = p.sl; break; }        // SL first when both touch in one candle (conservative)
                    if (tpHit) { result = "TP"; exitPx = p.tp; break; }
                }
                if (result == null && now - p.openedMs > (BLOCK_ENABLED && BLK_V2_ENABLED && BLK2_TIME_EXIT_ENABLED ? BLK2_MAX_HOLD_MS : PAPER_MAX_HOLD_MS)) {
                    double px = getLastPrice(pair);
                    result = "TIMEOUT";
                    exitPx = px > 0 ? px : p.entry;
                }
                if (result != null) {
                    if (PARAMS.anyEnabled() && p.qty > 0) portfolioAddRealized(estimateRealizedNet(p.isLong, p.qty, p.entry, exitPx, PARAMS));
                    logPaperClosed(pair, p, result, exitPx);
                    it.remove();
                }
            } catch (Exception e) {
                System.err.println("updatePaperTrades " + pair + ": " + e.getMessage());
            }
        }
    }

    private static synchronized void logPaperClosed(String pair, PaperTrade p, String result, double exitPx) {
        double risk = Math.abs(p.entry - p.sl);
        double move = p.isLong ? exitPx - p.entry : p.entry - exitPx;
        double r = risk > 0 ? move / risk : 0;
        long heldMin = (System.currentTimeMillis() - p.openedMs) / 60_000L;
        System.out.printf("[PAPER-CLOSED] %s %s result=%s entry=%.6f exit=%.6f R=%.2f held=%dmin | %s%n",
                pair, p.isLong ? "LONG" : "SHORT", result, p.entry, exitPx, r, heldMin, p.ctx);
        if (!LOG_TRADES_CSV) return;
        try {
            File f = new File(PAPER_LOG_FILE);
            boolean fresh = !f.exists();
            try (PrintWriter pw = new PrintWriter(new FileWriter(f, true))) {
                if (fresh) pw.println("closed_utc,pair,direction,result,entry,sl,tp,exit_price,r_multiple,held_min,context");
                pw.printf("%s,%s,%s,%s,%.8f,%.8f,%.8f,%.8f,%.2f,%d,\"%s\"%n", Instant.now(), pair,
                        p.isLong ? "LONG" : "SHORT", result, p.entry, p.sl, p.tp, exitPx, r, heldMin, p.ctx);
            }
        } catch (Exception e) {
            System.err.println("paper log write failed: " + e.getMessage());
        }
    }

    // =========================================================================
    // LIVE order execution — unchanged except the revalidation call at the top and state persistence at the end
    // =========================================================================
    private static boolean executeEntry(String pair, boolean isLong, String ctx, Set<String> active) {
        try {
            // Immediate pre-order revalidation on FRESH candles + the latest price (stage 1 + stage 2, all AND rules).
            Revalidation rv = revalidateBeforeOrder(pair, isLong);
            double currentPrice = rv.price;
            long signalMs = System.currentTimeMillis();
            if (rv.reason != null) {
                System.out.println("SIGNAL CANCELLED - " + pair + " - " + rv.reason);
                return false;
            }
            // Portfolio gate with FRESH exchange numbers (liquidation / cooldown / max positions / max deployed margin).
            String pg = portfolioGateFresh();
            if (pg != null) {
                System.out.println("SIGNAL CANCELLED - " + pair + " - portfolio gate: " + pg);
                return false;
            }
            // isLong = !isLong; // change kiya hai to swap buy and sell orders
            double tickSize = getTickSize(pair);
            SlTp pre = computeFixedSlTp(isLong, currentPrice, tickSize);
            if (!pre.ok) {
                System.out.println("SKIP - " + pair + " - " + pre.reason);
                return false;
            }
            double rawQty = FIXED_MARGIN / (currentPrice * USDT_INR_RATE);
            QtyResult q = sizeQuantity(rawQty, currentPrice, INTEGER_QTY_PAIRS.contains(pair), instrumentCache.get(pair));
            if (q.qty <= 0) {
                System.out.println("SKIP - " + pair + " - " + q.reason);
                return false;
            }
            double qty = q.qty;

            System.out.println("\n==== " + pair + " — " + (isLong ? "LONG" : "SHORT") + (BLOCK_ENABLED ? " (BLOCK SCORE: 4H bias + confirmation blocks)" : SWING_ENABLED ? " (SWING: 4H bias + 1H pullback/reclaim)" : MOMO_V3_ENABLED ? " (MOMO V3)" : " (MOMO: 15M/1H/4H/24H momentum + 15M EMA10/20 cross)") + " ====");
            System.out.printf("  Price=%.6f preSL=%.6f preTP=%.6f | Qty=%.6f Lev=%dx%n", currentPrice, pre.sl, pre.tp, qty, LEVERAGE);

            String side = isLong ? "buy" : "sell";
            JSONObject orderResp = placeFuturesOrder(side, pair, qty, LEVERAGE,
                    "email_notification", "isolated", "INR", currentPrice);
            if (orderResp == null || !orderResp.has("id")) {
                System.out.println("  Order failed/rejected: " + orderResp);
                return false;
            }
            String orderId = orderResp.getString("id");
            System.out.println("  Order placed! id=" + orderId);
            lastTradeTime.put(pair, System.currentTimeMillis());
            invalidatePositionsCache();

            double entry = getEntryPrice(pair, orderId);
            if (entry <= 0) {
                System.out.println("  Entry not confirmed within window — cancelling unfilled limit order " + orderId);
                boolean cancelled = cancelOrder(orderId);
                sleepMs(CANCEL_VERIFY_DELAY_MS);
                JSONObject posAfter = findPosition(pair);
                double avg = posAfter == null ? 0 : posAfter.optDouble("avg_price", 0);
                if (avg <= 0) {
                    if (cancelled) {
                        System.out.println("  Unfilled order cancelled — no position opened for " + pair);
                        lastTradeTime.remove(pair);
                    } else {
                        System.out.println("  WARNING: cancel of order " + orderId + " for " + pair
                                + " NOT confirmed — it may still be LIVE on the exchange, check manually");
                    }
                    return false;
                }
                System.out.println("  Order filled before the cancel took effect — continuing with fill price " + avg);
            }

            JSONObject pos = findPosition(pair);
            double filledQty = pos == null ? 0 : Math.abs(pos.optDouble("active_pos", 0));
            if (isPartialFill(qty, filledQty)) {
                System.out.printf("  PARTIAL FILL: requested=%.6f filled=%.6f — cancelling remainder%n", qty, filledQty);
                cancelOrder(orderId);
                sleepMs(CANCEL_VERIFY_DELAY_MS);
                pos = findPosition(pair);
                filledQty = pos == null ? 0 : Math.abs(pos.optDouble("active_pos", 0));
            }
            double avgEntry = pos == null ? 0 : pos.optDouble("avg_price", 0);
            if (avgEntry <= 0) {
                System.out.println("  Could not read the average entry price — safety sweep will protect the position");
                active.add(pair);
                return true;
            }
            System.out.printf("  Entry confirmed: avg=%.6f filledQty=%.6f (requested %.6f)%n", avgEntry, filledQty, qty);

            SlTp fin = computeFixedSlTp(isLong, avgEntry, tickSize);
            String posId = pos.optString("id", null);
            if (posId == null) posId = getPositionId(pair);
            if (!fin.ok) {
                System.out.println("  Cannot compute SL/TP from the fill price (" + fin.reason + ") — closing the position");
                if (posId == null || !closePosition(posId)) System.out.println("  CRITICAL: position " + pair + " is open WITHOUT protection — close it manually");
                return false;
            }
            System.out.println("[ENTRY] " + pair + " Side=" + (isLong ? "LONG" : "SHORT"));
            System.out.printf("  Entry=%.6f SL=%.6f TP=%.6f Risk=%.6f SL%%=%.2f TP%%=%.2f | trailing=%s%n",
                    avgEntry, fin.sl, fin.tp, fin.risk, FIXED_SL_PERCENT, FIXED_TP_PERCENT,
                    TRAILING_ENABLED ? "armed (activates at " + TRAIL_ACTIVATION_PERCENT + "% profit)" : "disabled");

            if (posId == null) {
                System.out.println("  Position ID not found after retries — safety sweep will handle it");
            } else if (!setTpSlWithRetry(posId, fin.tp, fin.sl, pair) && !stopLossPresent(pair)) {
                System.out.println("  SL protection could NOT be established — closing the position immediately");
                if (!closePosition(posId)) System.out.println("  CRITICAL: position " + pair + " is open WITHOUT stop loss — close it manually");
                return false;
            }
            TradeInfo trade = new TradeInfo();
            trade.isLong = isLong; trade.entry = avgEntry; trade.sl = fin.sl; trade.tp = fin.tp;
            trade.initialSl = fin.sl; trade.risk = fin.risk;
            trade.maxPrice = avgEntry; trade.minPrice = avgEntry;
            trade.openedMs = System.currentTimeMillis();
            trade.ctx = ctx;
            trade.qty = filledQty > 0 ? filledQty : qty;
            trade.snap = entrySnapshot(pair, isLong) + "," + execSnapshot(lastBook.get(pair), isLong, currentPrice, avgEntry, System.currentTimeMillis() - signalMs);
            tradeState.put(pair, trade);
            saveTradeState();
            active.add(pair);
            portfolioDeployedMarginUsdt += newPositionMarginUsdt();
            invalidatePositionsCache();
            return true;
        } catch (Exception e) {
            System.err.println("executeEntry " + pair + ": " + e.getMessage());
            return false;
        }
    }

    private static boolean cancelOrder(String orderId) {
        for (int attempt = 1; attempt <= CANCEL_MAX_RETRIES; attempt++) {
            try {
                JSONObject body = new JSONObject();
                body.put("timestamp", Instant.now().toEpochMilli());
                body.put("id", orderId);
                String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/orders/cancel", body.toString());
                System.out.println("  Cancel response (attempt " + attempt + "/" + CANCEL_MAX_RETRIES + "): " + resp);
                if (!isErrorResponse(resp)) return true;
            } catch (Exception e) {
                System.err.println("cancelOrder attempt " + attempt + ": " + e.getMessage());
            }
            sleepMs(CANCEL_RETRY_DELAY_MS);
        }
        return false;
    }

    private static boolean closePosition(String posId) {
        try {
            JSONObject body = new JSONObject();
            body.put("timestamp", Instant.now().toEpochMilli());
            body.put("id", posId);
            String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/positions/exit", body.toString());
            System.out.println("  Emergency close response: " + resp);
            return !isErrorResponse(resp);
        } catch (Exception e) {
            System.err.println("closePosition: " + e.getMessage());
            return false;
        }
    }

    private static boolean stopLossPresent(String pair) {
        try {
            JSONObject p = findPosition(pair);
            return p != null && p.optDouble("stop_loss_trigger", 0) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    // =========================================================================
    // Closed-trade logging (approximate exit reason + MFE/MAE in R) -> console + CSV
    // =========================================================================
    private static void handleClosedTrades(Set<String> active) {
        handleClosedTrades(active, CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE::getLastPrice);
    }
    // priceFn gives the last price of a pair (the portfolio pass shares its cached prices; the self-tests inject a fake)
    static void handleClosedTrades(Set<String> active, java.util.function.ToDoubleFunction<String> priceFn) {
        boolean removed = false;
        for (Iterator<Map.Entry<String, TradeInfo>> it = tradeState.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, TradeInfo> en = it.next();
            if (active.contains(en.getKey())) continue;
            double px = priceFn.applyAsDouble(en.getKey());
            // positions closed on their own (SL / TP / trailing) are booked into the portfolio cycle as realized PnL
            if (!portfolioClosedPairs.containsKey(en.getKey())) portfolioRecordIndividualClose(en.getKey(), en.getValue(), px);
            logClosedTrade(en.getKey(), en.getValue(), px);
            it.remove();
            removed = true;
        }
        if (removed) saveTradeState();     // closed positions are dropped from the persisted state too
    }

    static String classifyExit(TradeInfo t, double lastPx) {
        if (lastPx <= 0 || t.risk <= 0) return "UNKNOWN";
        double dTp = Math.abs(lastPx - t.tp), dSl = Math.abs(lastPx - t.sl);
        if (Math.min(dTp, dSl) > 0.35 * t.risk) return "OTHER(manual/liquidation?)";
        return dTp < dSl ? "TP(approx)" : "SL(approx)";
    }

    static double[] mfeMaeR(TradeInfo t) {
        if (t.risk <= 0) return new double[]{0, 0};
        double mfe = t.isLong ? (t.maxPrice - t.entry) : (t.entry - t.minPrice);
        double mae = t.isLong ? (t.entry - t.minPrice) : (t.maxPrice - t.entry);
        return new double[]{Math.max(0, mfe) / t.risk, Math.max(0, mae) / t.risk};
    }

    private static synchronized void logClosedTrade(String pair, TradeInfo t, double lastPx) {
        // positions closed by the portfolio profit target are labelled explicitly instead of guessed from the price
        String pr = portfolioClosedPairs.remove(pair);      // set when the position was closed by a portfolio close-all
        String exit = pr != null ? pr : classifyExit(t, lastPx);
        double[] m = mfeMaeR(t);
        long heldMin = t.openedMs > 0 ? (System.currentTimeMillis() - t.openedMs) / 60_000L : -1;
        System.out.printf("[CLOSED] %s %s exit=%s entry=%.6f initialSl=%.6f finalSl=%.6f finalTp=%.6f lastPx=%.6f held=%dmin trailing=%s MFE=%.2fR MAE=%.2fR | %s%n",
                pair, t.isLong ? "LONG" : "SHORT", exit, t.entry, t.initialSl, t.sl, t.tp, lastPx, heldMin,
                t.trailActive ? "was active" : "never activated", m[0], m[1], t.ctx);
        if (!LOG_TRADES_CSV || selfTestMode) return;
        try {
            File f = new File(TRADE_LOG_FILE);
            boolean fresh = !f.exists();
            try (PrintWriter pw = new PrintWriter(new FileWriter(f, true))) {
                if (fresh) pw.println("closed_utc,pair,direction,exit_approx,entry,initial_sl,final_sl,tp,last_price,held_min,mfe_r,mae_r,context,"
                        + SNAP_HEADER + ",opened_utc,be_done,trail_active,mfe_pct,mae_pct,exit_pct,final_sl_pct");
                double sg = t.isLong ? 1 : -1, e = t.entry > 0 ? t.entry : 1;
                String snap = t.snap == null || t.snap.isEmpty() ? SNAP_EMPTY : t.snap;
                pw.printf("%s,%s,%s,%s,%.8f,%.8f,%.8f,%.8f,%.8f,%d,%.2f,%.2f,\"%s\",%s,%s,%s,%s,%.2f,%.2f,%.2f,%.2f%n",
                        Instant.now(), pair, t.isLong ? "LONG" : "SHORT", exit, t.entry, t.initialSl, t.sl, t.tp,
                        lastPx, heldMin, m[0], m[1], t.ctx, snap, t.openedMs > 0 ? Instant.ofEpochMilli(t.openedMs).toString() : "",
                        t.beDone, t.trailActive,
                        (t.isLong ? t.maxPrice - e : e - t.minPrice) / e * 100, (t.isLong ? e - t.minPrice : t.maxPrice - e) / e * 100,
                        lastPx > 0 ? sg * (lastPx - e) / e * 100 : 0, sg * (t.sl - e) / e * 100);
            }
        } catch (Exception e) {
            System.err.println("trade log write failed: " + e.getMessage());
        }
    }

    private static boolean isActivePosition(JSONObject p) {
        return p.optDouble("active_pos", 0) > 0
                || p.optDouble("locked_margin", 0) > 0
                || p.optDouble("avg_price", 0) > 0
                || p.optDouble("take_profit_trigger", 0) > 0
                || p.optDouble("stop_loss_trigger", 0) > 0;
    }

    // One API call -> all open positions by pair. Null if the call fails (caller must NOT treat that as "no positions").
    private static Map<String, JSONObject> getOpenPositionsMap() {
        try {
            JSONObject body = new JSONObject();
            body.put("timestamp", Instant.now().toEpochMilli());
            body.put("page", "1");
            body.put("size", "100");
            body.put("margin_currency_short_name", new String[]{"INR", "USDT"});
            String resp = authPost(BASE_URL + "/exchange/v1/derivatives/futures/positions", body.toString());
            JSONArray arr = parsePositionsResponse(resp);
            Map<String, JSONObject> m = new LinkedHashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.getJSONObject(i);
                String pair = p.optString("pair", "");
                if (!pair.isEmpty() && isActivePosition(p)) m.put(pair, p);
            }
            return m;
        } catch (Exception e) {
            System.err.println("getOpenPositionsMap: " + e.getMessage());
            return null;
        }
    }

    // A positions response must be a JSON array, or a single position object. An error body is turned into an exception so the
    // caller sees an API FAILURE (null) instead of a bogus "no positions" (which would wipe state / confirm a liquidation).
    static JSONArray parsePositionsResponse(String resp) {
        if (resp == null || resp.trim().isEmpty()) throw new IllegalStateException("empty positions response");
        String t = resp.trim();
        if (t.startsWith("[")) return new JSONArray(t);
        JSONObject o = new JSONObject(t);
        if (!o.has("pair") && (isErrorResponse(t) || o.has("message") || o.has("error") || o.has("code")))
            throw new IllegalStateException("unexpected positions response: " + (t.length() > 120 ? t.substring(0, 120) : t));
        return o.has("pair") ? new JSONArray().put(o) : new JSONArray();
    }

    private static Map<String, JSONObject> getOpenPositionsMapCached(long maxAgeMs) {
        long now = System.currentTimeMillis();
        if (maxAgeMs > 0 && posCache != null && now - posCacheAt <= maxAgeMs) return posCache;
        Map<String, JSONObject> m = getOpenPositionsMap();
        if (m != null) { posCache = m; posCacheAt = now; } else posCache = null;
        return m;
    }

    private static void invalidatePositionsCache() { posCache = null; }

    static double getLivePrice(String pair) {
        long now = System.currentTimeMillis();
        double[] c = priceCache.get(pair);
        if (c != null && now - (long) c[1] <= PRICE_CACHE_MS) return c[0];
        double p = getLastPrice(pair);
        if (p > 0) priceCache.put(pair, new double[]{p, now});
        return p;
    }

    // Fresh exchange numbers right before an order: null = entry allowed. An API failure blocks the entry (safe side).
    private static String portfolioGateFresh() {
        Map<String, PosRec> fresh = toRecs(getOpenPositionsMapCached(0));
        if (fresh == null) return "positions API failed — cannot verify the portfolio limits";
        int n = 0; double dep = 0;
        for (PosRec r : fresh.values()) if (r.open()) { n++; dep += positionMargin(r.q, r.avg, r.lev); }
        portfolioOpenCount = n; portfolioDeployedMarginUsdt = dep;
        return portfolioEntryBlockedReason(System.currentTimeMillis(), n, dep, newPositionMarginUsdt());
    }

    private static void runTrailingPass() {
        lastTrailPassMs = System.currentTimeMillis();
        if (portfolioLiquidating()) { System.out.println("[TRAIL] portfolio liquidation in progress — trailing pass skipped"); return; }
        Map<String, JSONObject> positions = getOpenPositionsMapCached(POSITIONS_CACHE_MS);
        if (positions == null) {
            System.err.println("[TRAIL] positions API failed — trailing pass skipped (no changes made)");
            return;
        }
        for (Map.Entry<String, JSONObject> en : positions.entrySet()) {
            try {
                trailOne(en.getKey(), en.getValue());
            } catch (Exception e) {
                System.err.println("[TRAIL] " + en.getKey() + ": " + e.getMessage());
            }
        }
    }

    static JSONObject portfolioToJson(PortfolioState s) {
        JSONObject j = new JSONObject();
        j.put("cycleId", s.cycleId); j.put("cycleStartMs", s.cycleStartMs); j.put("peakNet", s.peakNet);
        j.put("beActive", s.beActive); j.put("trailActive", s.trailActive); j.put("floorActive", s.floorActive);
        j.put("floor", s.floor); j.put("floorSource", s.floorSource); j.put("realizedNet", s.realizedNet);
        j.put("liquidating", s.liquidating); j.put("liquidationReason", s.liquidationReason);
        j.put("liquidationStartMs", s.liquidationStartMs); j.put("liquidationRounds", s.liquidationRounds);
        j.put("liquidationNet", s.liquidationNet);
        j.put("reentryUntilMs", s.reentryUntilMs); j.put("riskPauseUntilMs", s.riskPauseUntilMs);
        j.put("lastExitReason", s.lastExitReason); j.put("lastFinalPnl", s.lastFinalPnl); j.put("lastCycleEndMs", s.lastCycleEndMs);
        return j;
    }

    static PortfolioState portfolioFromJson(JSONObject j) {
        PortfolioState s = new PortfolioState();
        s.cycleId = j.optLong("cycleId", 0); s.cycleStartMs = j.optLong("cycleStartMs", 0); s.peakNet = j.optDouble("peakNet", 0);
        s.beActive = j.optBoolean("beActive", false); s.trailActive = j.optBoolean("trailActive", false);
        s.floorActive = j.optBoolean("floorActive", false); s.floor = j.optDouble("floor", 0);
        s.floorSource = j.optString("floorSource", ""); s.realizedNet = j.optDouble("realizedNet", 0);
        s.liquidating = j.optBoolean("liquidating", false); s.liquidationReason = j.optString("liquidationReason", "");
        s.liquidationStartMs = j.optLong("liquidationStartMs", 0); s.liquidationRounds = j.optInt("liquidationRounds", 0);
        s.liquidationNet = j.optDouble("liquidationNet", 0);
        s.reentryUntilMs = j.optLong("reentryUntilMs", 0); s.riskPauseUntilMs = j.optLong("riskPauseUntilMs", 0);
        s.lastExitReason = j.optString("lastExitReason", ""); s.lastFinalPnl = j.optDouble("lastFinalPnl", 0);
        s.lastCycleEndMs = j.optLong("lastCycleEndMs", 0);
        return s;
    }

    // Atomic write (temp file + rename), same pattern as the trade state.
    private static synchronized void savePortfolioState() {
        try {
            File target = new File(portfolioStateFile);
            File tmp = new File(portfolioStateFile + ".tmp");
            Files.write(tmp.toPath(), portfolioToJson(pState).toString(2).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicNotSupported) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.err.println("savePortfolioState failed: " + e.getMessage());
        }
    }

    static void loadPortfolioState() {
        File f = new File(portfolioStateFile);
        if (!f.exists()) { System.out.println("[PORTFOLIO] no saved portfolio state (" + portfolioStateFile + ") — starting fresh"); return; }
        try {
            pState = portfolioFromJson(new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)));
            System.out.printf("[PORTFOLIO] state restored: cycle #%d active=%s peak=%.4f USDT BE=%s trail=%s floor=%s liquidating=%s%n",
                    pState.cycleId, pState.cycleStartMs > 0, pState.peakNet, pState.beActive, pState.trailActive,
                    pState.floorActive ? String.format("%.4f", pState.floor) : "none", pState.liquidating);
        } catch (Exception e) {
            System.err.println("[PORTFOLIO] could not read " + portfolioStateFile + " (" + e.getMessage() + ") — backing it up, starting fresh");
            try { Files.move(f.toPath(), new File(portfolioStateFile + ".corrupt").toPath(), StandardCopyOption.REPLACE_EXISTING); }
            catch (Exception ignored) {}
            pState = new PortfolioState();
        }
    }

    // basis in USDT
    static double portfolioBasisUsdt(double lockedMarginUsdt) {
        return lockedMarginUsdt;
    }

    // Net PnL of one position given a price (fees estimated on both sides; funding = net funding PAID, positive = cost)
    static PortfolioMetrics computeMetrics(List<PosView> views, double realizedCycle, PortfolioParams p) {
        PortfolioMetrics m = new PortfolioMetrics();
        for (PosView v : views) {
            m.n++;
            m.gross     += positionPnl(v.q, v.avg, v.px);
            m.margin    += positionMargin(v.q, v.avg, v.lev);
            m.entryFees += Math.abs(v.q) * v.avg * p.feeFactor();
            m.exitFees  += Math.abs(v.q) * v.px  * p.feeFactor();
            m.funding   += v.funding;
        }
        m.realized = realizedCycle;
        m.net = m.gross - m.entryFees - m.exitFees - m.funding + m.realized;
        applyThresholds(m, p);
        return m;
    }

    // basis + every threshold in USDT (all percentages are % of the basis)
    static void applyThresholds(PortfolioMetrics m, PortfolioParams p) {
        m.basis = portfolioBasisUsdt(m.margin);
        m.targetAmt  = m.basis * p.targetPct / 100.0;
        m.beTrigAmt  = m.basis * p.beTrigPct / 100.0;
        m.beLockAmt  = p.beEnabled ? m.basis * p.beLockPct / 100.0 : 0.0;
        m.trActAmt   = m.basis * p.trActPct / 100.0;
        m.maxLossAmt = m.basis * p.maxLossPct / 100.0;
    }

    // Updates peak / breakeven / trailing floor (monotonic) and decides whether the whole portfolio must be closed.
    // Priority: HARD TP  >  RISK LIMIT  >  protected floor (trailing / breakeven).
    static PortfolioDecision decidePortfolio(PortfolioState st, PortfolioMetrics m, PortfolioParams p) {
        PortfolioDecision d = new PortfolioDecision();
        if (!(m.basis > 0)) return d;
        final double eps = 1e-9;
        if (m.net > st.peakNet + eps) { st.peakNet = m.net; d.stateChanged = true; }

        if (p.targetEnabled && m.net >= m.targetAmt - eps) {
            d.exitReason = EXIT_HARD_TP;
            d.detail = String.format("net %.4f >= target %.4f USDT (%.2f%%)", m.net, m.targetAmt, p.targetPct);
            return d;
        }
        if (p.maxLossEnabled && m.net <= -m.maxLossAmt + eps) {
            d.exitReason = EXIT_RISK_LIMIT;
            d.detail = String.format("net %.4f <= -%.4f USDT (-%.2f%%)", m.net, m.maxLossAmt, p.maxLossPct);
            return d;
        }
        if (p.beEnabled && !st.beActive && st.peakNet >= m.beTrigAmt - eps) {
            st.beActive = true; d.stateChanged = true;
            d.events.add(String.format("[PORTFOLIO-BE] breakeven protection ACTIVATED at net %.4f USDT (trigger %.4f)", m.net, m.beTrigAmt));
        }
        if (p.trEnabled && !st.trailActive && st.peakNet >= m.trActAmt - eps) {
            st.trailActive = true; d.stateChanged = true;
            d.events.add(String.format("[PORTFOLIO-TRAIL] trailing profit lock ACTIVATED at net %.4f USDT (activation %.4f)", m.net, m.trActAmt));
        }
        // ProtectedProfit = max(BreakevenLockAmount, Peak - AllowedGiveback)
        double cand = Double.NEGATIVE_INFINITY;
        String src = "";
        if (st.beActive) { cand = m.beLockAmt; src = EXIT_BREAKEVEN; }
        if (st.trailActive) {
            double tf = Math.max(m.beLockAmt, st.peakNet - st.peakNet * p.trGivebackPct / 100.0);
            if (tf > cand + eps || cand == Double.NEGATIVE_INFINITY) { cand = tf; src = tf > m.beLockAmt + eps ? EXIT_TRAILING : EXIT_BREAKEVEN; }
        }
        if (cand > Double.NEGATIVE_INFINITY && (!st.floorActive || cand > st.floor + eps)) {
            double old = st.floor; boolean had = st.floorActive;
            st.floor = cand; st.floorActive = true; st.floorSource = src; d.stateChanged = true;
            d.events.add(String.format("%s protected profit floor %s -> %.4f USDT (peak %.4f)", EXIT_TRAILING.equals(src) ? "[PORTFOLIO-TRAIL]" : "[PORTFOLIO-BE]",
                    had ? String.format("%.4f", old) : "none", st.floor, st.peakNet));
        }
        if (st.floorActive && m.net <= st.floor + eps) {
            d.exitReason = EXIT_TRAILING.equals(st.floorSource) ? EXIT_TRAILING : EXIT_BREAKEVEN;
            d.detail = String.format("net %.4f <= protected floor %.4f USDT (peak %.4f)", m.net, st.floor, st.peakNet);
        }
        return d;
    }

    // estimated realized PnL of a fully closed position, net of both fees (USDT)
    static double estimateRealizedNet(boolean isLong, double qtyAbs, double entry, double exit, PortfolioParams p) {
        double gross = (exit - entry) * (isLong ? qtyAbs : -qtyAbs);
        return gross - qtyAbs * (entry + exit) * p.feeFactor();
    }

    static double inr(double usdt) { return usdt * USDT_INR_RATE; }

    private static void persistState(PortfolioOps ops) { if (ops.persist()) savePortfolioState(); }

    // Why a NEW entry is not allowed right now (null = allowed). newMarginUsdt = margin the new position would lock.
    static String portfolioEntryBlockedReason(long now, int openCount, double deployedMarginUsdt, double newMarginUsdt) {
        PortfolioState st = pState;
        if (st.liquidating) return "portfolio liquidation in progress (" + st.liquidationReason + ")";
        if (now < st.riskPauseUntilMs) return "portfolio risk pause for another " + ((st.riskPauseUntilMs - now) / 60_000L) + " min";
        if (now < st.reentryUntilMs) return "portfolio re-entry cooldown for another " + ((st.reentryUntilMs - now) / 1000L) + "s";
        if (PORTFOLIO_MAX_OPEN_POSITIONS > 0 && openCount >= PORTFOLIO_MAX_OPEN_POSITIONS)
            return "PORTFOLIO_MAX_OPEN_POSITIONS (" + PORTFOLIO_MAX_OPEN_POSITIONS + ") reached";
        return null;
    }

    // ---------------------------------------------------------------------------------------------
    // One portfolio pass (single-threaded; re-entrancy guarded)
    // ---------------------------------------------------------------------------------------------
    static void portfolioPass(PortfolioOps ops) {
        if (portfolioBusy) return;
        portfolioBusy = true;
        try {
            portfolioPassInner(ops);
        } catch (Exception e) {
            System.err.println("[PORTFOLIO] pass error: " + e.getMessage());
        } finally {
            portfolioBusy = false;
        }
    }

    private static void portfolioPassInner(PortfolioOps ops) {
        PortfolioState st = pState;
        long now = ops.now();
        Map<String, PosRec> all = ops.fetchOpen();
        if (all == null) {
            System.err.println("[PORTFOLIO] positions API failed — no portfolio decision this pass" + (st.liquidating ? " (liquidation continues on the next pass)" : ""));
            return;
        }
        List<PosRec> open = new ArrayList<>();
        Set<String> openPairs = new HashSet<>();
        for (PosRec r : all.values()) if (r.open()) { open.add(r); openPairs.add(r.pair); }
        ops.closedAccounting(openPairs);          // positions that closed on their own -> realized PnL is booked into the cycle

        double dep = 0;
        for (PosRec r : open) dep += positionMargin(r.q, r.avg, r.lev);
        portfolioOpenCount = open.size();
        portfolioDeployedMarginUsdt = dep;
        portfolioSnapshotMs = now;

        if (open.isEmpty()) {
            if (st.liquidating) finalizeLiquidation(ops, now);
            else if (st.cycleStartMs > 0) endCycleNaturally(ops, now);
            return;
        }
        if (st.cycleStartMs == 0) {
            st.cycleId++; st.cycleStartMs = now; st.peakNet = 0;
            System.out.println("[PORTFOLIO-RESET] new portfolio cycle #" + st.cycleId + " started with " + open.size() + " position(s)");
            persistState(ops);
        }
        if (st.liquidating) { liquidationStep(ops, open, now); return; }

        // ---- net PnL: every price/position value must be known, otherwise NO decision (never a fake zero) ----
        List<PosView> views = new ArrayList<>();
        String why = null;
        for (PosRec r : open) {
            double px = ops.price(r.pair);
            if (!(px > 0)) { why = "no price for " + r.pair; break; }
            if (!(r.avg > 0)) { why = "no average entry for " + r.pair; break; }
            if (!(r.lev > 0)) { why = "no leverage for " + r.pair; break; }
            PosView v = new PosView();
            v.pair = r.pair; v.q = r.q; v.avg = r.avg; v.px = px; v.lev = r.lev; v.funding = 0;
            views.add(v);
        }
        if (why != null) {
            if (now - portfolioIncompleteLogMs >= 30_000L) { System.err.println("[PORTFOLIO] incomplete data (" + why + ") — exit decision skipped this pass"); portfolioIncompleteLogMs = now; }
            return;
        }
        PortfolioMetrics m = computeMetrics(views, st.realizedNet, PARAMS);
        PortfolioDecision d = decidePortfolio(st, m, PARAMS);
        for (String ev : d.events) System.out.println(ev);
        if (now - portfolioLastLogMs >= PORTFOLIO_STATUS_LOG_MS || d.exitReason != null) {
            System.out.printf("  [PORTFOLIO] cycle #%d | %d position(s) | basis=LOCKED_MARGIN %.2f USDT (INR %.0f) | lockedMargin=%.2f USDT (INR %.0f)%n",
                    st.cycleId, m.n, m.basis, inr(m.basis), m.margin, inr(m.margin));
            System.out.printf("  [PORTFOLIO] grossPnL=%.4f | fees(entry %.4f + exit %.4f) | funding=%.4f%s | realized(est)=%.4f | NET=%.4f USDT (INR %.2f) = %.2f%% of basis%n",
                    m.gross, m.entryFees, m.exitFees, m.funding, " (not provided by the positions API -> excluded)", m.realized, m.net, inr(m.net), m.net / m.basis * 100.0);
            System.out.printf("  [PORTFOLIO-TARGET] target=%.2f%% = %.4f USDT (INR %.2f) | peak=%.4f | BE=%s | trailing=%s | protectedFloor=%s%n",
                    PARAMS.targetPct, m.targetAmt, inr(m.targetAmt), st.peakNet, st.beActive ? "ACTIVE" : "waiting", st.trailActive ? "ACTIVE" : "waiting",
                    st.floorActive ? String.format("%.4f USDT (%s)", st.floor, st.floorSource) : "none");
            portfolioLastLogMs = now;
        }
        if (d.stateChanged) persistState(ops);
        if (d.exitReason == null) return;

        // ---- exit condition hit: start the liquidation (state is persisted BEFORE any close request is sent) ----
        st.liquidating = true; st.liquidationReason = d.exitReason; st.liquidationStartMs = now;
        st.liquidationRounds = 0; st.liquidationNet = m.net;
        closeRequestedAt.clear(); closeAttempts.clear();
        persistState(ops);
        String tag = EXIT_HARD_TP.equals(d.exitReason) ? "[PORTFOLIO-TARGET]" : EXIT_TRAILING.equals(d.exitReason) ? "[PORTFOLIO-TRAIL]"
                : EXIT_BREAKEVEN.equals(d.exitReason) ? "[PORTFOLIO-BE]" : "[PORTFOLIO]";
        System.out.printf("%s %s — %s | closing ALL %d position(s), new entries stopped%n", tag, d.exitReason, d.detail, open.size());
        System.out.printf("[PORTFOLIO-LIQUIDATION] started: reason=%s net=%.4f USDT (INR %.2f) peak=%.4f%n", d.exitReason, m.net, inr(m.net), st.peakNet);
        liquidationStep(ops, open, now);
    }

    // Sends close requests (at most one per pair per PORTFOLIO_CLOSE_RETRY_INTERVAL_MS), verifies against the exchange,
    // and finalizes only when the exchange confirms that NO position is left. Retried on every pass until then.
    private static void liquidationStep(PortfolioOps ops, List<PosRec> open, long now) {
        PortfolioState st = pState;
        st.liquidationRounds++;
        int sent = 0, failed = 0, waiting = 0;
        for (PosRec r : open) {
            long last = closeRequestedAt.getOrDefault(r.pair, 0L);
            if (last > 0 && now - last < PORTFOLIO_CLOSE_RETRY_INTERVAL_MS) { waiting++; continue; }     // no duplicate close request
            closeRequestedAt.put(r.pair, now);
            int attempt = closeAttempts.merge(r.pair, 1, Integer::sum);
            boolean ok = r.id != null && !r.id.isEmpty() && ops.close(r, st.liquidationReason);
            if (ok) { sent++; portfolioClosedPairs.put(r.pair, st.liquidationReason); }
            else {
                failed++;
                System.err.println("[PORTFOLIO-LIQUIDATION] close request FAILED for " + r.pair + " (attempt " + attempt + ") — will retry");
            }
        }
        System.out.printf("[PORTFOLIO-LIQUIDATION] round %d: requested=%d failed=%d pendingVerification=%d of %d open%n", st.liquidationRounds, sent, failed, waiting, open.size());
        ops.sleep(PORTFOLIO_CLOSE_VERIFY_DELAY_MS);
        Map<String, PosRec> after = ops.fetchOpenFresh();
        if (after == null) {
            System.err.println("[PORTFOLIO-LIQUIDATION] cannot verify (positions API failed) — liquidation stays active, retry next pass");
            persistState(ops);
            return;
        }
        List<String> left = new ArrayList<>();
        for (PosRec r : after.values()) if (r.open()) left.add(r.pair);
        if (left.isEmpty()) { finalizeLiquidation(ops, ops.now()); return; }
        System.out.println("[PORTFOLIO-LIQUIDATION] still open on the exchange: " + left + " — retrying");
        persistState(ops);
    }

    private static void finalizeLiquidation(PortfolioOps ops, long now) {
        PortfolioState st = pState;
        ops.closedAccounting(new HashSet<String>());      // logs the closed trades (labelled with the portfolio exit reason)
        double fin = st.liquidationNet;
        System.out.printf("[PORTFOLIO-LIQUIDATION] ALL positions confirmed closed after %d round(s). Reason=%s%n", st.liquidationRounds, st.liquidationReason);
        System.out.printf("[PORTFOLIO-RESET] cycle #%d final realized portfolio PnL ≈ %.4f USDT (INR %.2f) [estimate from the last marks + fees; actual fills may differ] | peak was %.4f%n",
                st.cycleId, fin, inr(fin), st.peakNet);
        st.lastExitReason = st.liquidationReason; st.lastFinalPnl = fin; st.lastCycleEndMs = now;
        if (EXIT_RISK_LIMIT.equals(st.liquidationReason)) {
            st.riskPauseUntilMs = now + PORTFOLIO_RISK_PAUSE_MS;
            System.out.println("[PORTFOLIO-RESET] max-loss reached — new entries paused for " + (PORTFOLIO_RISK_PAUSE_MS / 60_000L) + " min");
        }
        resetCycle(st);
        st.reentryUntilMs = now + PORTFOLIO_REENTRY_PAUSE_MS;
        closeRequestedAt.clear(); closeAttempts.clear(); portfolioClosedPairs.clear();
        System.out.println("[PORTFOLIO-RESET] peak / breakeven / trailing / cycle state reset; fresh cycle starts with the next position (re-entry cooldown " + (PORTFOLIO_REENTRY_PAUSE_MS / 1000L) + "s)");
        persistState(ops);
    }

    private static void endCycleNaturally(PortfolioOps ops, long now) {
        PortfolioState st = pState;
        System.out.printf("[PORTFOLIO-RESET] cycle #%d ended: every position closed on its own (SL/TP/trailing). Realized(est)=%.4f USDT (INR %.2f), peak was %.4f%n",
                st.cycleId, st.realizedNet, inr(st.realizedNet), st.peakNet);
        st.lastExitReason = "ALL_CLOSED_INDIVIDUALLY"; st.lastFinalPnl = st.realizedNet; st.lastCycleEndMs = now;
        resetCycle(st);
        persistState(ops);
    }

    private static void resetCycle(PortfolioState st) {
        st.cycleStartMs = 0; st.peakNet = 0; st.beActive = false; st.trailActive = false; st.floorActive = false;
        st.floor = 0; st.floorSource = ""; st.realizedNet = 0;
        st.liquidating = false; st.liquidationReason = ""; st.liquidationRounds = 0; st.liquidationStartMs = 0; st.liquidationNet = 0;
    }

    // Realized PnL of a position that closed on its own (SL / TP / trailing) is booked into the running cycle.
    static void portfolioAddRealized(double pnlUsdt) {
        if (pState.cycleStartMs == 0) pState.cycleStartMs = System.currentTimeMillis();
        pState.realizedNet += pnlUsdt;
    }

    private static void portfolioRecordIndividualClose(String pair, TradeInfo t, double lastPx) {
        if (!PARAMS.anyEnabled()) return;
        if (t.qty <= 0) { System.err.println("[PORTFOLIO] realized PnL of " + pair + " not booked: quantity unknown (older saved state) — net may be slightly off this cycle"); return; }
        String ex = classifyExit(t, lastPx);
        double exitPx = ex.startsWith("TP") ? t.tp : ex.startsWith("SL") ? t.sl : lastPx;
        if (!(exitPx > 0)) { System.err.println("[PORTFOLIO] realized PnL of " + pair + " not booked: exit price unknown"); return; }
        double pnl = estimateRealizedNet(t.isLong, t.qty, t.entry, exitPx, PARAMS);
        portfolioAddRealized(pnl);
        System.out.printf("  [PORTFOLIO] %s closed on its own (%s) — realized(est) %.4f USDT booked into cycle #%d (cycle realized now %.4f)%n", pair, ex, pnl, pState.cycleId, pState.realizedNet);
        if (!selfTestMode) savePortfolioState();
    }

    // =========================================================================
    // LIVE / PAPER adapters
    // =========================================================================
    private static Map<String, PosRec> toRecs(Map<String, JSONObject> m) {
        if (m == null) return null;
        Map<String, PosRec> out = new LinkedHashMap<>();
        for (Map.Entry<String, JSONObject> en : m.entrySet()) {
            JSONObject p = en.getValue();
            PosRec r = new PosRec();
            r.pair = en.getKey();
            r.id = p.optString("id", "");
            r.q = p.optDouble("active_pos", 0);
            r.avg = p.optDouble("avg_price", 0);
            double lev = p.optDouble("leverage", 0);
            r.lev = lev > 0 ? lev : LEVERAGE;        // the exchange value when present; the bot's configured leverage otherwise
            out.put(r.pair, r);
        }
        return out;
    }

    // Entry point from runCycle and from inside the scan loop (rate limited; fastest of the two intervals wins)
    private static void runPortfolioProfitCheck() {
        if (!PARAMS.anyEnabled()) return;
        long now = System.currentTimeMillis();
        long gap = PARAMS.trEnabled ? Math.min(PORTFOLIO_CHECK_INTERVAL_MS, PORTFOLIO_TRAILING_CHECK_INTERVAL_MS) : PORTFOLIO_CHECK_INTERVAL_MS;
        if (now - lastPortfolioCheckMs < gap) return;
        lastPortfolioCheckMs = now;
        portfolioPass(currentOps());
    }

    private static boolean portfolioLiquidating() { return PARAMS.anyEnabled() && pState.liquidating; }

    // Keeps retrying a running liquidation until the exchange confirms everything is closed (bounded per call; the main loop calls again).
    private static void drainLiquidation(PortfolioOps ops) {
        long until = System.currentTimeMillis() + PORTFOLIO_LIQUIDATION_LOOP_MAX_MS;
        while (pState.liquidating && System.currentTimeMillis() < until) {
            ops.sleep(Math.max(1000L, PORTFOLIO_CLOSE_RETRY_INTERVAL_MS));
            portfolioPass(ops);
        }
    }

    // Capital-based sanity warnings for the configured numbers
    static void validatePortfolioConfig() {
        if (PORTFOLIO_BREAKEVEN_ENABLED && PORTFOLIO_BREAKEVEN_LOCK_PERCENT >= PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT)
            System.err.println("WARNING: PORTFOLIO_BREAKEVEN_LOCK_PERCENT should be below PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT");
        if (PORTFOLIO_PROFIT_TARGET_ENABLED && PORTFOLIO_TRAILING_ENABLED && PORTFOLIO_TRAILING_ACTIVATION_PERCENT >= PORTFOLIO_PROFIT_TARGET_PERCENT)
            System.err.println("WARNING: PORTFOLIO_TRAILING_ACTIVATION_PERCENT should be below PORTFOLIO_PROFIT_TARGET_PERCENT (the hard target would always fire first)");
        if (PORTFOLIO_BREAKEVEN_ENABLED && PORTFOLIO_TRAILING_ENABLED && PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT > PORTFOLIO_TRAILING_ACTIVATION_PERCENT)
            System.err.println("WARNING: PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT is above PORTFOLIO_TRAILING_ACTIVATION_PERCENT");
        double perMarginInr = FIXED_MARGIN / LEVERAGE;
        System.out.printf("[PORTFOLIO] basis = CURRENT LOCKED MARGIN (live from exchange) | one position locks ~INR %.0f margin | max %d positions%n",
                perMarginInr, PORTFOLIO_MAX_OPEN_POSITIONS);
        System.out.printf("[PORTFOLIO] target %.2f%% | BE trigger %.2f%% lock %.2f%% | trail activation %.2f%% giveback %.0f%% of peak | max loss %.2f%%  (all %% of locked margin)%n",
                PORTFOLIO_PROFIT_TARGET_PERCENT, PORTFOLIO_BREAKEVEN_TRIGGER_PERCENT, PORTFOLIO_BREAKEVEN_LOCK_PERCENT, PORTFOLIO_TRAILING_ACTIVATION_PERCENT,
                PORTFOLIO_TRAILING_GIVEBACK_PERCENT, PORTFOLIO_MAX_LOSS_PERCENT);
    }

    static final Map<String, Long> BLK2_EXIT_CHECKED = new ConcurrentHashMap<>();
    private static void trailOne(String pair, JSONObject pos) {
        double signedQty = pos.optDouble("active_pos", 0);
        double avg = pos.optDouble("avg_price", 0);
        if (Math.abs(signedQty) <= 0 || avg <= 0) return;           // closed / not filled yet -> nothing to trail
        double px = getLivePrice(pair);
        if (px <= 0) return;                                        // no price -> no decision
        double tick = getTickSize(pair);
        double exSl = pos.optDouble("stop_loss_trigger", 0);
        double exTp = pos.optDouble("take_profit_trigger", 0);
        long now = System.currentTimeMillis();
        boolean dirty = false;

        // ---- 1. state: reuse the persisted one, or (re)build it from the exchange ----
        TradeInfo t = tradeState.get(pair);
        if (t != null && t.entry > 0 && Math.abs(avg - t.entry) / t.entry * 100.0 > TRAIL_ENTRY_MISMATCH_PCT) {
            System.out.printf("  [TRAIL] %s saved entry %.6f differs from exchange avg %.6f — treating as a NEW position, state rebuilt%n", pair, t.entry, avg);
            t = null;
        }
        if (t == null) {
            t = new TradeInfo();
            t.isLong = signedQty >= 0;
            t.entry = avg; t.sl = exSl; t.tp = exTp; t.initialSl = exSl;
            t.risk = exSl > 0 ? Math.abs(avg - exSl) : 0;
            t.maxPrice = Math.max(avg, px); t.minPrice = Math.min(avg, px);
            t.openedMs = now; t.ctx = "recovered-from-exchange";
            tradeState.put(pair, t);
            dirty = true;
        } else if (priceDiffers(avg, t.entry, tick)) {
            System.out.printf("  [TRAIL] %s average entry changed %.6f -> %.6f (extra/partial fill) — entry updated%n", pair, t.entry, avg);
            t.entry = avg;
            dirty = true;
        }

        if (Math.abs(t.qty - Math.abs(signedQty)) > 1e-12) { t.qty = Math.abs(signedQty); dirty = true; }   // quantity for the portfolio realized-PnL estimate

        // ---- 2. highest / lowest price since entry ----
        if (px > t.maxPrice) { t.maxPrice = px; dirty = true; }
        if (px < t.minPrice) { t.minPrice = px; dirty = true; }

        if (BLOCK_ENABLED && BLK_V2_ENABLED && !"recovered-from-exchange".equals(t.ctx) && t.openedMs > 0) {
            String why = null;
            if (BLK2_TIME_EXIT_ENABLED && now - t.openedMs > BLK2_MAX_HOLD_MS) why = "time exit " + (BLK2_MAX_HOLD_MS / 60_000L) + " min";
            else if (BLK2_EARLY_EXIT_ENABLED && now - t.openedMs > FIVE_MIN_MS) {
                long c5 = alignedStart(now, FIVE_MIN_MS, 0L);
                Long chk = BLK2_EXIT_CHECKED.get(pair);
                if ((chk == null || chk != c5) && now - c5 > 15_000L) {
                    BLK2_EXIT_CHECKED.put(pair, c5);
                    Series5 s5 = getSeries(pair, now);
                    int d = s5 == null ? 0 : blk2Cross5m(s5, now);
                    if (d != 0 && d != (t.isLong ? 1 : -1)) why = "early exit: 5M EMA9/21 crossed against the position";
                }
            }
            if (why != null) {
                String id = pos.optString("id", "");
                System.out.printf("  [V2-EXIT] %s %s %s | entry %.6f px %.6f%n", pair, t.isLong ? "LONG" : "SHORT", why, t.entry, px);
                if (!id.isEmpty() && closePosition(id)) { invalidatePositionsCache(); return; }
                System.out.println("  [V2-EXIT] " + pair + " close request failed - SL/TP stay on the exchange, retry next pass");
            }
        }
        if (!TRAILING_ENABLED && !BREAKEVEN_ENABLED) { if (dirty) saveTradeState(); return; }

        // ---- 3. exchange must hold BOTH levels (the safety sweep restores missing ones) ----
        if (exSl <= 0 || exTp <= 0) {
            if (now - t.lastStatusLogMs >= TRAIL_STATUS_LOG_MS) {
                System.out.println("  [TRAIL] " + pair + " SL or TP missing on exchange (SL=" + exSl + " TP=" + exTp + ") — trailing paused, safety sweep will restore");
                t.lastStatusLogMs = now;
            }
            if (dirty) saveTradeState();
            return;
        }

        // ---- 4. manual change on the exchange -> adopt it, the NEW gap is maintained from now on ----
        if (t.sl <= 0 || t.tp <= 0 || priceDiffers(exSl, t.sl, tick) || priceDiffers(exTp, t.tp, tick)) {
            if (t.sl > 0 && t.tp > 0) {
                System.out.printf("  [TRAIL] %s SL/TP changed on the exchange (manual?): SL %.6f -> %.6f | TP %.6f -> %.6f | new gap=%.6f — adopted%n",
                        pair, t.sl, exSl, t.tp, exTp, Math.abs(exTp - exSl));
            }
            t.sl = exSl; t.tp = exTp;
            dirty = true;
        }

        // ---- 4b. break-even + profit lock: SL only (TP unchanged), one-time, never backwards ----
        if (BREAKEVEN_ENABLED && !t.beDone) {
            double beExtreme = t.isLong ? t.maxPrice : t.minPrice;
            BeStep b = computeBreakeven(t.isLong, t.entry, t.sl, beExtreme, tick);
            if (b.reached && !b.move) {
                t.beDone = true; dirty = true;       // SL is already better than the lock level (e.g. trailed) -> nothing to do
                System.out.printf("  [BREAKEVEN] %s %s trigger reached but SL=%.6f is already at/beyond lock level %.6f — no change%n",
                        pair, t.isLong ? "LONG" : "SHORT", t.sl, b.lockSl);
            } else if (b.reached && b.move && now >= t.nextTrailTryMs) {
                boolean beSane = t.isLong ? b.newSl < px : b.newSl > px;    // stop must be on the correct side of the market
                String beId = pos.optString("id", null);
                if (!beSane) {
                    if (now - t.lastStatusLogMs >= TRAIL_STATUS_LOG_MS) {
                        System.out.printf("  [BREAKEVEN] %s lock SL=%.6f not valid against price %.6f yet — will retry%n", pair, b.newSl, px);
                        t.lastStatusLogMs = now;
                    }
                } else if (beId == null || beId.isEmpty()) {
                    System.out.println("  [BREAKEVEN] " + pair + " position id missing — cannot update SL");
                } else {
                    double oldSl = t.sl;
                    boolean beOk = replaceTpSl(beId, pair, t.tp, b.newSl, tick, t.tp, t.sl);
                    if (beOk) {
                        t.sl = b.newSl; t.beDone = true; t.nextTrailTryMs = 0; dirty = true;
                        System.out.printf("  [BREAKEVEN-UPDATE] %s %s entry=%.6f price=%.6f best=%.6f | SL %.6f -> %.6f (lock %.2f%%) | TP %.6f unchanged%n",
                                pair, t.isLong ? "LONG" : "SHORT", t.entry, px, beExtreme, oldSl, t.sl, PROFIT_LOCK_PERCENT, t.tp);
                        saveTradeState();
                        return;                      // normal trailing continues from the next pass
                    } else {
                        t.nextTrailTryMs = now + TRAIL_RETRY_BACKOFF_MS;
                        System.out.printf("  [BREAKEVEN] %s SL update FAILED — keeping SL=%.6f TP=%.6f, retry in %ds%n", pair, t.sl, t.tp, TRAIL_RETRY_BACKOFF_MS / 1000);
                    }
                }
            }
        }
        if (!TRAILING_ENABLED) { if (dirty) saveTradeState(); return; }

        // ---- 5. trailing decision ----
        double extreme = t.isLong ? t.maxPrice : t.minPrice;
        TrailStep r = computeTrail(t.isLong, t.entry, t.sl, t.tp, extreme, t.trailActive, t.trailRef, tick);
        if (r.justActivated) {
            t.trailActive = true;
            t.trailRef = r.activationRef;
            dirty = true;
            System.out.printf("  [TRAIL] %s %s TRAILING ACTIVATED | entry=%.6f price=%.6f best=%.6f SL=%.6f TP=%.6f%n",
                    pair, t.isLong ? "LONG" : "SHORT", t.entry, px, extreme, t.sl, t.tp);
        }

        if (now - t.lastStatusLogMs >= TRAIL_STATUS_LOG_MS) {
            System.out.printf("  [TRAIL] %s %s entry=%.6f price=%.6f best=%.6f SL=%.6f TP=%.6f gap=%.6f trailing=%s | %s%n",
                    pair, t.isLong ? "LONG" : "SHORT", t.entry, px, extreme, t.sl, t.tp, Math.abs(t.tp - t.sl),
                    t.trailActive ? "ACTIVE" : "waiting", r.reason);
            t.lastStatusLogMs = now;
        }

        if (!r.move) { if (dirty) saveTradeState(); return; }
        if (now < t.nextTrailTryMs) { if (dirty) saveTradeState(); return; }          // backing off after a failed update

        // never place a stop on the wrong side of the market (would trigger instantly / be rejected)
        boolean sane = t.isLong ? (r.newSl < px && r.newTp > px) : (r.newSl > px && r.newTp < px);
        if (!sane) {
            System.out.printf("  [TRAIL] %s update skipped: new SL=%.6f / TP=%.6f not valid against price %.6f%n", pair, r.newSl, r.newTp, px);
            if (dirty) saveTradeState();
            return;
        }

        String posId = pos.optString("id", null);
        if (posId == null || posId.isEmpty()) {
            System.out.println("  [TRAIL] " + pair + " position id missing — cannot update TP/SL");
            if (dirty) saveTradeState();
            return;
        }

        // ---- 6. replace SL+TP on the exchange (verified by reading the position back) ----
        double oldSl = t.sl, oldTp = t.tp;
        boolean ok = replaceTpSl(posId, pair, r.newTp, r.newSl, tick, oldTp, oldSl);
        if (ok) {
            t.sl = r.newSl; t.tp = r.newTp;
            t.trailRef = r.newRef;
            t.lastTrailMs = now;
            t.nextTrailTryMs = 0;
            System.out.printf("  [TRAIL-UPDATE] %s %s entry=%.6f price=%.6f best=%.6f | SL %.6f -> %.6f | TP %.6f -> %.6f | shift=%.6f gap=%.6f (unchanged)%n",
                    pair, t.isLong ? "LONG" : "SHORT", t.entry, px, extreme, oldSl, t.sl, oldTp, t.tp, r.shift, Math.abs(t.tp - t.sl));
        } else {
            t.nextTrailTryMs = now + TRAIL_RETRY_BACKOFF_MS;
            System.out.printf("  [TRAIL] %s update FAILED — keeping SL=%.6f TP=%.6f, retry in %ds%n", pair, t.sl, t.tp, TRAIL_RETRY_BACKOFF_MS / 1000);
        }
        saveTradeState();
    }

    // Sets BOTH levels with one create_tpsl call and confirms by reading the position back. Never cancels first,
    // so the position is protected the whole time. If the position vanished meanwhile, returns false and does nothing.
    private static boolean replaceTpSl(String posId, String pair, double tp, double sl, double tick, double oldTp, double oldSl) {
        for (int attempt = 1; attempt <= TRAIL_UPDATE_MAX_RETRIES; attempt++) {
            setTpSl(posId, tp, sl, pair);
            sleepMs(TRAIL_VERIFY_DELAY_MS);
            try {
                JSONObject p = findPosition(pair);
                if (p == null || Math.abs(p.optDouble("active_pos", 0)) <= 0) {
                    System.out.println("  [TRAIL] " + pair + " position is closed — TP/SL update abandoned");
                    return false;
                }
                double nowSl = p.optDouble("stop_loss_trigger", 0), nowTp = p.optDouble("take_profit_trigger", 0);
                if (!priceDiffers(nowSl, sl, tick) && !priceDiffers(nowTp, tp, tick)) return true;
                System.out.printf("  [TRAIL] %s update not visible yet (attempt %d/%d): exchange SL=%.6f TP=%.6f, wanted SL=%.6f TP=%.6f%n",
                        pair, attempt, TRAIL_UPDATE_MAX_RETRIES, nowSl, nowTp, sl, tp);
            } catch (Exception e) {
                System.err.println("  [TRAIL] verify " + pair + " attempt " + attempt + ": " + e.getMessage());
            }
        }
        System.out.println("  [TRAIL] " + pair + " could not confirm the new TP/SL — restoring the previous levels");
        setTpSl(posId, oldTp, oldSl, pair);
        return false;
    }

    // =========================================================================
    // Reliability-only safety sweep: restores MISSING TP/SL only, never modifies one that is set.
    // (Uses the trailed levels from the persisted state, so a restored SL/TP is never worse than the trailed one.)
    // =========================================================================
    private static void ensureTpSlForOpenPositions() {
        if (portfolioLiquidating()) return;     // positions are being closed: no TP/SL restoration meanwhile
        try {
            Set<String> stillOpen = getActivePositions();
            if (stillOpen == null) return;
            for (String pair : stillOpen) {
                JSONObject pos = findPosition(pair);
                if (pos == null) continue;
                double avgPrice = pos.optDouble("avg_price", 0);
                double tpTrig   = pos.optDouble("take_profit_trigger", 0);
                double slTrig   = pos.optDouble("stop_loss_trigger", 0);
                if (avgPrice <= 0) continue;
                if (tpTrig > 0 && slTrig > 0) continue;

                System.out.println("  [SWEEP] " + pair + " missing TP and/or SL — restoring protection...");
                boolean isLong = pos.optDouble("active_pos", 0) >= 0;
                double tick = getTickSize(pair);

                TradeInfo trade = tradeState.get(pair);
                double sl, tp;
                if (trade != null && trade.sl > 0 && trade.tp > 0) {
                    sl = trade.sl; tp = trade.tp;
                } else {
                    SlTp fb = computeFixedSlTp(isLong, avgPrice, tick);
                    if (!fb.ok) {
                        System.out.println("  [SWEEP] " + pair + " — cannot compute fixed SL/TP: " + fb.reason);
                        continue;
                    }
                    sl = fb.sl; tp = fb.tp;
                    System.out.println("  [SWEEP] " + pair + " — no recorded trade state; using fixed % from average entry");
                }
                if (slTrig > 0) sl = slTrig;
                if (tpTrig > 0) tp = tpTrig;

                String posId = pos.optString("id", null);
                if (posId != null) {
                    System.out.printf("  [SWEEP] %s SL=%.6f TP=%.6f%n", pair, sl, tp);
                    setTpSlWithRetry(posId, tp, sl, pair);
                    if (trade == null) {
                        TradeInfo nt = new TradeInfo();
                        nt.isLong = isLong; nt.entry = avgPrice; nt.sl = sl; nt.tp = tp;
                        nt.initialSl = sl; nt.risk = Math.abs(avgPrice - sl);
                        nt.maxPrice = avgPrice; nt.minPrice = avgPrice;
                        nt.openedMs = System.currentTimeMillis();
                        nt.ctx = "recovered-after-restart";
                        tradeState.put(pair, nt);
                        saveTradeState();
                    } else {
                        trade.sl = sl; trade.tp = tp;
                        saveTradeState();
                    }
                } else {
                    System.out.println("  [SWEEP] " + pair + " — position ID missing, cannot set TP/SL");
                }
            }
        } catch (Exception e) {
            System.err.println("ensureTpSlForOpenPositions: " + e.getMessage());
        }
    }

    private static boolean setTpSlWithRetry(String posId, double tp, double sl, String pair) {
        for (int attempt = 1; attempt <= TPSL_MAX_RETRIES; attempt++) {
            setTpSl(posId, tp, sl, pair);
            sleepMs(TPSL_RETRY_DELAY_MS);
            try {
                JSONObject pos = findPosition(pair);
                if (pos != null && pos.optDouble("take_profit_trigger", 0) > 0
                        && pos.optDouble("stop_loss_trigger", 0) > 0) {
                    System.out.println("  TP/SL confirmed set on attempt " + attempt + " for " + pair);
                    return true;
                }
            } catch (Exception ignored) {}
            System.out.println("  TP/SL not confirmed yet (attempt " + attempt + "/" + TPSL_MAX_RETRIES + ") for " + pair + " — retrying...");
        }
        System.out.println("  WARNING: TP/SL could not be confirmed after " + TPSL_MAX_RETRIES + " attempts for " + pair
                + " — will be retried by the next cycle's safety sweep");
        return false;
    }

    private static void check(String name, boolean cond) {
        testsRun++;
        if (!cond) testsFailed++;
        System.out.println((cond ? "  PASS  " : "  FAIL  ") + name);
    }

    // =========================================================================
    // MOMO v2 - decision
    // =========================================================================
    static final String[] MOMO_TF_NAMES = {"15M", "1H", "4H", "24H"};
    static final long[]   MOMO_TF_MS    = {15 * MIN_MS, HOUR_MS, 4 * HOUR_MS, 24 * HOUR_MS};
    static final double[] MOMO_TF_THRESHOLD = {MOMO_CHANGE_15M, MOMO_CHANGE_1H, MOMO_CHANGE_4H, MOMO_CHANGE_24H};

    static class Eval {
        String signal = "NO TRADE";    // BUY / SELL / NO TRADE
        String code = "";
        String reason = "";
        int dir;                       // stage-1 candidate: +1 LONG, -1 SHORT, 0 none
        double price;
        double[] changes = new double[MOMO_TF_MS.length];   // rolling % change per timeframe
        String tfsHit = "";            // timeframes whose change passed the threshold in the trade direction
        double emaFast, emaSlow;       // 15M EMA10 / EMA20 of the last closed 15M candle
        long candleOpen;               // start of the 15M candle of the EMA cross = signal id (one entry per cross)
        double macd1h = Double.NaN;    // 1H MACD histogram, % of price, signed: + = in the trade direction
        double adx15 = Double.NaN;     // 15M ADX(14)
        String trigReason = "";
        String v3 = "";                // V3 indicator readings at the signal (trade-log context)
    }

    // Rolling % change: `price` vs the close of the last 5M candle that had closed `tfMs` ago. NaN = not enough / stale data.
    static double rollingChange(Series5 s, double price, long nowMs, long tfMs) {
        if (s == null || s.n == 0 || !(price > 0)) return Double.NaN;
        long at = nowMs - tfMs;
        int idx = -1;
        for (int i = s.n - 1; i >= 0; i--) if (s.t[i] + FIVE_MIN_MS <= at) { idx = i; break; }
        if (idx < 0 || at - (s.t[idx] + FIVE_MIN_MS) > 10 * MIN_MS || !(s.c[idx] > 0)) return Double.NaN;
        return (price - s.c[idx]) / s.c[idx] * 100.0;
    }

    static double[] momoChanges(Series5 s, double price, long nowMs) {
        double[] c = new double[MOMO_TF_MS.length];
        for (int k = 0; k < c.length; k++) c[k] = rollingChange(s, price, nowMs, MOMO_TF_MS[k]);
        return c;
    }

    // +1 = only LONG thresholds hit, -1 = only SHORT, 0 = none, 2 = both (conflict)
    static int momoDirection(double[] c) {
        boolean up = false, dn = false;
        for (int k = 0; k < c.length; k++) {
            if (Double.isNaN(c[k])) continue;
            if (c[k] >= MOMO_TF_THRESHOLD[k]) up = true;
            if (c[k] <= -MOMO_TF_THRESHOLD[k]) dn = true;
        }
        return up && dn ? 2 : up ? 1 : dn ? -1 : 0;
    }

    // Average traded notional of the last VOLUME_AVG_BARS closed 5M candles (USDT). NaN = volume not provided.
    static double avgNotional(Series5 s, long nowMs) {
        int end = closedEnd(s, alignedStart(nowMs, FIVE_MIN_MS, 0L));
        if (end < VOLUME_AVG_BARS) return Double.NaN;
        double sum = 0;
        for (int i = end - VOLUME_AVG_BARS; i < end; i++) { if (s.v[i] < 0) return Double.NaN; sum += s.v[i] * s.c[i]; }
        return sum / VOLUME_AVG_BARS;
    }

    // ---- scanner: every symbol's rolling changes, used for the top-movers ranking and the market mood ----
    static final Map<String, double[]> MOMO_SCAN = new ConcurrentHashMap<>();     // symbol -> {change 15M, 1H, 4H, 24H, time ms}

    static void momoRecord(String pair, Series5 s, long nowMs) {
        if (s == null || s.n == 0) { MOMO_SCAN.remove(pair); return; }
        double nt = avgNotional(s, nowMs);
        if (!pair.equals(MOOD_BTC_PAIR) && ENTRY_LIQUIDITY_CHECK_ENABLED && !Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) { MOMO_SCAN.remove(pair); return; }
        double[] c = momoChanges(s, s.c[s.n - 1], nowMs);
        double[] rec = Arrays.copyOf(c, c.length + 1);
        rec[c.length] = nowMs;
        MOMO_SCAN.put(pair, rec);
    }

    static Map<String, double[]> momoFresh(long nowMs) {
        Map<String, double[]> m = new HashMap<>();
        for (Map.Entry<String, double[]> e : MOMO_SCAN.entrySet()) {
            double[] v = e.getValue();
            if (nowMs - (long) v[v.length - 1] <= MOMO_RANK_FRESH_MS) m.put(e.getKey(), v);
        }
        return m;
    }

    // null = the symbol is in the top MOMO_TOP_N gainers (dir > 0) / losers (dir < 0) of AT LEAST ONE timeframe, otherwise the reason
    static String momoRankProblem(String pair, int dir, long nowMs, int universe) {
        Map<String, double[]> fresh = momoFresh(nowMs);
        int need = (int) Math.ceil(universe * MOMO_MIN_SCANNED_FRACTION);
        if (fresh.size() < need) return "scanner warming up: " + fresh.size() + " of " + need + " symbols scanned";
        double[] mine = fresh.get(pair);
        if (mine == null) return "scanner: no fresh / liquid change for " + pair;
        StringBuilder why = new StringBuilder();
        for (int k = 0; k < MOMO_TF_MS.length; k++) {
            double m = mine[k], th = MOMO_TF_THRESHOLD[k];
            if (Double.isNaN(m) || (dir > 0 ? m < th : m > -th)) continue;
            int rank = 1;
            for (double[] v : fresh.values()) {
                double x = v[k];
                if (!Double.isNaN(x) && (dir > 0 ? x > m : x < m)) rank++;
            }
            if (rank <= MOMO_TOP_N) return null;
            why.append(String.format(" %s rank %d", MOMO_TF_NAMES[k], rank));
        }
        return why.length() == 0 ? "scanner: no timeframe beyond its minimum" : "scanner: not in the top " + MOMO_TOP_N + (dir > 0 ? " gainers" : " losers") + ":" + why;
    }

    // Market mood: +1 LONG, -1 SHORT, 0 neutral / unknown. desc[0] receives a readable summary.
    static int marketMood(long nowMs, int universe, String[] desc) {
        Map<String, double[]> fresh = momoFresh(nowMs);
        int need = (int) Math.ceil(universe * MOMO_MIN_SCANNED_FRACTION);
        if (fresh.size() < need) { if (desc != null) desc[0] = "unknown (" + fresh.size() + " of " + need + " symbols scanned)"; return 0; }
        int n4 = 0, up4 = 0, dn4 = 0, n24 = 0, up24 = 0, dn24 = 0;
        for (double[] v : fresh.values()) {
            if (!Double.isNaN(v[2])) { n4++; if (v[2] > 0) up4++; else if (v[2] < 0) dn4++; }
            if (!Double.isNaN(v[3])) { n24++; if (v[3] > 0) up24++; else if (v[3] < 0) dn24++; }
        }
        double[] btc = fresh.get(MOOD_BTC_PAIR);
        double btc24 = btc == null ? Double.NaN : btc[3];
        double pu4 = n4 > 0 ? 100.0 * up4 / n4 : 0, pd4 = n4 > 0 ? 100.0 * dn4 / n4 : 0;
        double pu24 = n24 > 0 ? 100.0 * up24 / n24 : 0, pd24 = n24 > 0 ? 100.0 * dn24 / n24 : 0;
        int mood = 0;
        if (pd4 >= MOOD_BREADTH_PERCENT && pd24 >= MOOD_BREADTH_PERCENT && btc24 < 0) mood = -1;
        else if (pu4 >= MOOD_BREADTH_PERCENT && pu24 >= MOOD_BREADTH_PERCENT && btc24 > 0) mood = 1;
        if (desc != null) desc[0] = String.format("%s | 4H: %.0f%% up / %.0f%% down | 24H: %.0f%% up / %.0f%% down | BTC 24H %.2f%%",
                mood > 0 ? "LONG" : mood < 0 ? "SHORT" : "NEUTRAL", pu4, pd4, pu24, pd24, btc24);
        return mood;
    }

    // ---- entry-time snapshot for the trade log (coin + BTC rolling changes, signed so + = in the trade direction, market breadth) ----
    static final String ENTRY_HEADER = "coin_ch15m,coin_ch1h,coin_ch4h,coin_ch24h,btc_ch15m,btc_ch1h,btc_ch4h,btc_ch24h,"
            + "btc_ch15m_sgn,btc_ch1h_sgn,btc_ch4h_sgn,btc_ch24h_sgn,mood,breadth_up4h,breadth_dn4h,breadth_up24h,breadth_dn24h,scanned";
    static final String EXEC_HEADER = "spread_pct,bid_depth_usdt,ask_depth_usdt,book_imbalance,signal_price,fill_price,slippage_pct,fill_sec";
    static final String SNAP_HEADER = ENTRY_HEADER + "," + EXEC_HEADER;
    static final String SNAP_EMPTY = commas(SNAP_HEADER.split(",").length - 1);
    static final String ENTRY_EMPTY = commas(ENTRY_HEADER.split(",").length - 1);

    // execution quality at entry: order book (read just before the order), signal price vs actual fill.
    // slippage_pct > 0 = filled WORSE than the signal price (LONG higher / SHORT lower). book_imbalance = (bid-ask)/(bid+ask) depth.
    static String execSnapshot(BookInfo b, boolean isLong, double signalPx, double fillPx, long fillMs) {
        StringBuilder sb = new StringBuilder();
        if (b != null) {
            double mid = (b.bid + b.ask) / 2.0, dep = b.bidNotional + b.askNotional;
            sb.append(mid > 0 ? String.format(Locale.ROOT, "%.4f", (b.ask - b.bid) / mid * 100.0) : "").append(',')
              .append(fmt2(b.bidNotional)).append(',').append(fmt2(b.askNotional)).append(',')
              .append(fmt2(dep > 0 ? (b.bidNotional - b.askNotional) / dep : Double.NaN)).append(',');
        } else sb.append(",,,,");
        double slip = signalPx > 0 && fillPx > 0 ? (isLong ? 1 : -1) * (fillPx - signalPx) / signalPx * 100.0 : Double.NaN;
        sb.append(signalPx > 0 ? BigDecimal.valueOf(signalPx).toPlainString() : "").append(',')
          .append(fillPx > 0 ? BigDecimal.valueOf(fillPx).toPlainString() : "").append(',')
          .append(Double.isNaN(slip) ? "" : String.format(Locale.ROOT, "%.4f", slip)).append(',')
          .append(String.format(Locale.ROOT, "%.1f", fillMs / 1000.0));
        return sb.toString();
    }
    static String entrySnapshot(String pair, boolean isLong) {
        try {
            long now = System.currentTimeMillis();
            Map<String, double[]> fresh = momoFresh(now);
            double[] c = fresh.get(pair), b = fresh.get(MOOD_BTC_PAIR);
            double sg = isLong ? 1 : -1;
            int n4 = 0, up4 = 0, dn4 = 0, n24 = 0, up24 = 0, dn24 = 0;
            for (double[] v : fresh.values()) {
                if (!Double.isNaN(v[2])) { n4++; if (v[2] > 0) up4++; else if (v[2] < 0) dn4++; }
                if (!Double.isNaN(v[3])) { n24++; if (v[3] > 0) up24++; else if (v[3] < 0) dn24++; }
            }
            int mood = marketMood(now, COINS_TO_TRADE.length, null);
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < 4; k++) sb.append(fmt2(c == null ? Double.NaN : c[k])).append(',');
            for (int k = 0; k < 4; k++) sb.append(fmt2(b == null ? Double.NaN : b[k])).append(',');
            for (int k = 0; k < 4; k++) sb.append(fmt2(b == null ? Double.NaN : sg * b[k])).append(',');
            sb.append(mood > 0 ? "LONG" : mood < 0 ? "SHORT" : "NEUTRAL").append(',')
              .append(fmt2(n4 > 0 ? 100.0 * up4 / n4 : Double.NaN)).append(',').append(fmt2(n4 > 0 ? 100.0 * dn4 / n4 : Double.NaN)).append(',')
              .append(fmt2(n24 > 0 ? 100.0 * up24 / n24 : Double.NaN)).append(',').append(fmt2(n24 > 0 ? 100.0 * dn24 / n24 : Double.NaN)).append(',')
              .append(fresh.size());
            return sb.toString();
        } catch (Exception e) {
            return ENTRY_EMPTY;
        }
    }
    static String commas(int n) { StringBuilder b = new StringBuilder(); for (int i = 0; i < n; i++) b.append(','); return b.toString(); }
    static String fmt2(double v) { return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%.2f", v); }

    // null = the trade direction is allowed by the market mood
    static String moodProblem(int dir, long nowMs, int universe) {
        if (!MOOD_FILTER_ENABLED) return null;
        String[] d = new String[1];
        int mood = marketMood(nowMs, universe, d);
        if (mood != 0 && mood != dir) return "market mood " + d[0] + " - " + (dir > 0 ? "LONG" : "SHORT") + " blocked";
        // BTC 4H guard: BTC is moving hard AGAINST the trade right now -> no entry in that direction
        if (MOOD_BTC_4H_BLOCK_PERCENT > 0) {
            double[] btc = momoFresh(nowMs).get(MOOD_BTC_PAIR);
            double btc4h = btc == null ? Double.NaN : btc[2];
            if (!Double.isNaN(btc4h) && dir * btc4h <= -MOOD_BTC_4H_BLOCK_PERCENT)
                return String.format("BTC 4H %.2f%% against the trade (limit %.1f%%) - %s blocked", btc4h, MOOD_BTC_4H_BLOCK_PERCENT, dir > 0 ? "LONG" : "SHORT");
        }
        return null;
    }

    // 15M EMA10 / EMA20 cross on CLOSED 15M candles. Returns the start of the cross candle, or -1 (reason in r).
    static long momoEmaCross(Series5 s, long nowMs, int dir, Eval r) {
        long cur15 = alignedStart(nowMs, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS);
        Bars b = aggComplete(s, FIFTEEN_MIN_MS, cur15);
        if (b.n < MOMO_EMA_SLOW * 3 || b.t[b.n - 1] != cur15 - FIFTEEN_MIN_MS) { r.trigReason = "not enough completed 15M candles / last closed 15M candle missing (have " + b.n + ")"; return -1; }
        double[] c = Arrays.copyOf(b.c, b.n);
        double[] f = emaSeries(c, MOMO_EMA_FAST), sl = emaSeries(c, MOMO_EMA_SLOW);
        int L = b.n - 1;
        r.emaFast = f[L]; r.emaSlow = sl[L];
        if (Double.isNaN(f[L]) || Double.isNaN(sl[L])) { r.trigReason = "15M EMA not ready"; return -1; }
        if (dir > 0 ? !(f[L] > sl[L]) : !(f[L] < sl[L])) { r.trigReason = String.format("15M EMA%d %.6f is not %s EMA%d %.6f", MOMO_EMA_FAST, f[L], dir > 0 ? "above" : "below", MOMO_EMA_SLOW, sl[L]); return -1; }
        for (int i = L; i > L - MOMO_CROSS_LOOKBACK && i >= 1; i--) {
            if (Double.isNaN(f[i - 1]) || Double.isNaN(sl[i - 1])) break;
            boolean cross = dir > 0 ? (f[i - 1] <= sl[i - 1] && f[i] > sl[i]) : (f[i - 1] >= sl[i - 1] && f[i] < sl[i]);
            if (cross) return b.t[i];
        }
        r.trigReason = "no 15M EMA" + MOMO_EMA_FAST + "/EMA" + MOMO_EMA_SLOW + " cross " + (dir > 0 ? "up" : "down") + " in the last " + MOMO_CROSS_LOOKBACK + " closed 15M candles";
        return -1;
    }

    // 1H MACD(12,26,9) histogram of the last CLOSED 1H candle as % of price, signed (+ = in direction dir). NaN = not enough history.
    static double macdHist1h(Series5 s, long nowMs, int dir) {
        long cur1h = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b = aggComplete(s, HOUR_MS, cur1h);
        if (b.n < 60 || b.t[b.n - 1] != cur1h - HOUR_MS) return Double.NaN;
        double kf = 2.0 / 13, ks = 2.0 / 27, kg = 2.0 / 10, ef = b.c[0], es = b.c[0], sig = 0;
        for (int i = 0; i < b.n; i++) {
            ef = b.c[i] * kf + ef * (1 - kf); es = b.c[i] * ks + es * (1 - ks);
            double m = ef - es;
            sig = i == 0 ? m : m * kg + sig * (1 - kg);
            if (i == b.n - 1) return dir * (m - sig) / b.c[i] * 100.0;
        }
        return Double.NaN;
    }

    // 15M ADX(14) (Wilder) of the last CLOSED 15M candle. NaN = not enough history.
    static double adx15m(Series5 s, long nowMs) {
        long cur15 = alignedStart(nowMs, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS);
        Bars b = aggComplete(s, FIFTEEN_MIN_MS, cur15);
        if (b.n < 60 || b.t[b.n - 1] != cur15 - FIFTEEN_MIN_MS) return Double.NaN;
        double a = 1.0 / 14, atr = b.h[0] - b.l[0], p = 0, m = 0, adx = 0;
        for (int i = 1; i < b.n; i++) {
            double tr = Math.max(b.h[i] - b.l[i], Math.max(Math.abs(b.h[i] - b.c[i - 1]), Math.abs(b.l[i] - b.c[i - 1])));
            double up = b.h[i] - b.h[i - 1], dn = b.l[i - 1] - b.l[i];
            double pdm = up > dn && up > 0 ? up : 0, mdm = dn > up && dn > 0 ? dn : 0;
            atr = tr * a + atr * (1 - a); p = pdm * a + p * (1 - a); m = mdm * a + m * (1 - a);
            double pdi = atr > 0 ? 100 * p / atr : 0, mdi = atr > 0 ? 100 * m / atr : 0;
            double dx = pdi + mdi > 0 ? 100 * Math.abs(pdi - mdi) / (pdi + mdi) : 0;
            adx = dx * a + adx * (1 - a);
        }
        return adx;
    }


    // =========================================================================
    // MOMO V3 - candidate scanner, trend filters, 15M pullback + reclaim
    // =========================================================================
    private static final Map<String, Series5> hist1h = new ConcurrentHashMap<>();
    private static final Map<String, Long> hist1hHour = new ConcurrentHashMap<>();

    // 1H history (V3_HIST_1H candles) for candidate coins, refreshed at most once per hour (incremental).
    // The hour is only marked as fetched once the just-closed 1H candle is present, so a late candle is retried.
    private static Series5 getHistory1h(String pair, long nowMs) {
        long hour = alignedStart(nowMs, HOUR_MS, 0L);
        Series5 h = hist1h.get(pair);
        Long fetched = hist1hHour.get(pair);
        if (h != null && fetched != null && fetched == hour) return h;
        Series5 fresh = null;
        if (h != null && h.n > 0) {
            long need = (nowMs - h.t[h.n - 1]) / HOUR_MS + 3;
            if (need <= MAX_BARS_PER_CALL - 20) {
                Series5 inc = toSeries(sortByTime(fetchCandlesPaged(pair, "60", 60, (int) need)));
                if (inc != null && inc.n > 0) fresh = trimSeries(mergeSeries(h, inc), V3_HIST_1H);
            }
        }
        if (fresh == null) fresh = toSeries(sortByTime(fetchCandlesPaged(pair, "60", 60, V3_HIST_1H)));
        if (fresh == null || fresh.n == 0) return h;
        hist1h.put(pair, fresh);
        boolean lastClosedPresent = false;
        for (int i = fresh.n - 1; i >= 0; i--) if (fresh.t[i] == hour - HOUR_MS) { lastClosedPresent = true; break; }
        if (lastClosedPresent) hist1hHour.put(pair, hour); else hist1hHour.remove(pair);
        return fresh;
    }

    // completed 1H candle change (close vs previous close) from the 5M series: {change %, start of that 1H candle} or null
    static double[] v3Change1h(Series5 s5, long nowMs) {
        if (s5 == null || s5.n == 0) return null;
        long cur1h = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b = aggComplete(s5, HOUR_MS, cur1h);
        if (b.n < 2) return null;
        int L = b.n - 1;
        if (b.t[L] != cur1h - HOUR_MS || b.t[L - 1] != b.t[L] - HOUR_MS || !(b.c[L - 1] > 0)) return null;
        return new double[]{(b.c[L] - b.c[L - 1]) / b.c[L - 1] * 100.0, b.t[L]};
    }

    static final Map<String, double[]> V3_SCAN = new ConcurrentHashMap<>();   // pair -> {1H change %, start of that 1H candle}
    static final Map<String, Long>     V3_CAND = new ConcurrentHashMap<>();   // "pair|L" / "pair|S" -> candidate expiry ms

    static void v3Record(String pair, Series5 s5, long nowMs) {
        double nt = avgNotional(s5, nowMs);
        if (ENTRY_LIQUIDITY_CHECK_ENABLED && !Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) { V3_SCAN.remove(pair); return; }
        double[] c = v3Change1h(s5, nowMs);
        if (c == null) V3_SCAN.remove(pair); else V3_SCAN.put(pair, c);
    }

    // +1 = qualifies as LONG candidate on the latest completed 1H candle, -1 = SHORT, 0 = no. why[0] = reason (optional)
    static int v3Qualify(String pair, long nowMs, int universe, String[] why) {
        double[] me = V3_SCAN.get(pair);
        long hs = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS) - HOUR_MS;
        if (me == null || (long) me[1] != hs) { if (why != null) why[0] = "no completed 1H change"; return 0; }
        int cnt = 0, rankUp = 1, rankDn = 1;
        for (double[] v : V3_SCAN.values()) {
            if ((long) v[1] != hs) continue;
            cnt++;
            if (v[0] > me[0]) rankUp++;
            if (v[0] < me[0]) rankDn++;
        }
        int need = (int) Math.ceil(universe * MOMO_MIN_SCANNED_FRACTION);
        if (cnt < need) { if (why != null) why[0] = "1H ranking warming up: " + cnt + " of " + need; return 0; }
        if (me[0] >= V3_MIN_1H_CHANGE && rankUp <= V3_TOP_N) return 1;
        if (me[0] <= -V3_MIN_1H_CHANGE && rankDn <= V3_TOP_N) return -1;
        if (why != null) why[0] = String.format(Locale.ROOT, "1H %.2f%% (gainer rank %d / loser rank %d)", me[0], rankUp, rankDn);
        return 0;
    }

    // registers / refreshes the candidate (validity counts from the close of the qualifying 1H candle). Opposite side removed.
    static void v3UpdateCandidate(String pair, long nowMs, int universe) {
        int q = v3Qualify(pair, nowMs, universe, null);
        if (q == 0) return;
        long close1h = (long) V3_SCAN.get(pair)[1] + HOUR_MS;
        V3_CAND.put(pair + (q > 0 ? "|L" : "|S"), close1h + V3_CANDIDATE_VALID_MS);
        V3_CAND.remove(pair + (q > 0 ? "|S" : "|L"));
    }

    // +1 / -1 = active candidate direction, 0 = none (expired entries are removed)
    static int v3CandidateDir(String pair, long nowMs) {
        Long l = V3_CAND.get(pair + "|L"), sh = V3_CAND.get(pair + "|S");
        if (l != null && nowMs >= l) { V3_CAND.remove(pair + "|L"); l = null; }
        if (sh != null && nowMs >= sh) { V3_CAND.remove(pair + "|S"); sh = null; }
        return l != null ? 1 : sh != null ? -1 : 0;
    }

    // Full V3 decision for one direction. price/priceAgeMs = live price (stage 2); pass priceAgeMs < 0 when unknown.
    static Eval v3Evaluate(Series5 s5, Series5 s1h, double price, long priceAgeMs, long nowMs, int dir) {
        Eval r = new Eval();
        r.price = price;
        if (dir == 0) return fail(r, "v3_noCandidate", "not an active V3 candidate");
        if (!(price > 0) || Double.isInfinite(price)) return fail(r, "noPrice", "no valid price");
        String side = dir > 0 ? "LONG" : "SHORT";
        String bad = validate5m(s5, nowMs);
        if (bad != null) return fail(r, "5m_" + bad.substring(0, bad.indexOf(':')), bad);
        if (s1h == null || s1h.n == 0) return fail(r, "v3_no1h", "no 1H history");

        // ---- 4H coin trend ----
        long cur4 = alignedStart(nowMs, FOUR_HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b4 = aggComplete(s1h, HOUR_MS, FOUR_HOUR_MS, cur4);
        if (b4.n < V3_4H_MIN_CANDLES || b4.t[b4.n - 1] != cur4 - FOUR_HOUR_MS)
            return fail(r, "v3_4hHistory", "insufficient completed 4H history (" + b4.n + " of " + V3_4H_MIN_CANDLES + ") - coin excluded");
        double[] c4 = Arrays.copyOf(b4.c, b4.n);
        double e50 = emaSeries(c4, 50)[b4.n - 1], e200 = emaSeries(c4, 200)[b4.n - 1];
        double sep = Math.abs(e50 - e200) / e200 * 100.0;
        if (!(sep > V3_4H_NEUTRAL_PCT)) return fail(r, "v3_4hNeutral", String.format(Locale.ROOT, "%s: 4H EMA50/200 separation %.2f%% <= %.2f%% (neutral)", side, sep, V3_4H_NEUTRAL_PCT));
        if (dir > 0 ? !(e50 > e200) : !(e50 < e200)) return fail(r, "v3_4hTrend", String.format(Locale.ROOT, "%s: 4H EMA50 %.6g vs EMA200 %.6g against the trade", side, e50, e200));

        // ---- 1H coin trend ----
        long cur1 = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b1 = aggComplete(s1h, HOUR_MS, HOUR_MS, cur1);
        if (b1.n < 60 || b1.t[b1.n - 1] != cur1 - HOUR_MS) return fail(r, "v3_1hHistory", "last completed 1H candle missing / not enough 1H history (" + b1.n + ")");
        double[] c1 = Arrays.copyOf(b1.c, b1.n);
        int L1 = b1.n - 1;
        double h20 = emaSeries(c1, 20)[L1], h50 = emaSeries(c1, 50)[L1], hc = c1[L1];
        if (dir > 0 ? !(h20 > h50 && hc > h20) : !(h20 < h50 && hc < h20))
            return fail(r, "v3_1hTrend", String.format(Locale.ROOT, "%s: 1H EMA20 %.6g / EMA50 %.6g / close %.6g not aligned", side, h20, h50, hc));

        // ---- 15M pullback + reclaim on the last COMPLETED 15M candle ----
        long cur15 = alignedStart(nowMs, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS);
        Bars b = aggComplete(s5, FIFTEEN_MIN_MS, cur15);
        if (b.n < 60 || b.t[b.n - 1] != cur15 - FIFTEEN_MIN_MS) return fail(r, "v3_15mHistory", "last completed 15M candle missing / not enough 15M history (" + b.n + ")");
        int L = b.n - 1;
        double[] c = Arrays.copyOf(b.c, b.n);
        double[] f = emaSeries(c, 10), sl = emaSeries(c, 20);
        // ATR14 of the candles BEFORE the signal candle (the signal candle itself is excluded)
        double[] atr = calcATRSeries(Arrays.copyOf(b.h, L), Arrays.copyOf(b.l, L), Arrays.copyOf(b.c, L), 14);
        double a = atr[L - 1];
        double o = b.o[L], hi = b.h[L], lo = b.l[L], cl = b.c[L], rng = hi - lo;
        r.emaFast = f[L]; r.emaSlow = sl[L];
        if (Double.isNaN(f[L]) || Double.isNaN(sl[L]) || !(a > 0)) return fail(r, "v3_15mIndicators", "15M EMA / ATR not ready");
        if (!(rng > 0) || !(o > 0)) return fail(r, "v3_badCandle", "invalid / zero-range 15M candle");
        if (dir > 0 ? !(f[L] > sl[L]) : !(f[L] < sl[L])) return fail(r, "v3_15mTrend", String.format(Locale.ROOT, "%s: 15M EMA10 %.6g vs EMA20 %.6g against the trade", side, f[L], sl[L]));
        double touch = V3_DEEP_PULLBACK ? sl[L] : f[L];
        if (dir > 0 ? !(lo <= touch) : !(hi >= touch)) return fail(r, "v3_noPullback", String.format(Locale.ROOT, "%s: 15M candle did not pull back to EMA%s %.6g", side, V3_DEEP_PULLBACK ? "20" : "10", touch));
        if (dir > 0 ? !(cl > f[L]) : !(cl < f[L])) return fail(r, "v3_noReclaim", String.format(Locale.ROOT, "%s: 15M close %.6g did not reclaim EMA10 %.6g", side, cl, f[L]));
        if (dir > 0 ? !(cl > o) : !(cl < o)) return fail(r, "v3_candleColor", side + ": reclaim candle is not " + (dir > 0 ? "bullish" : "bearish"));
        double pos = dir > 0 ? (cl - lo) / rng : (hi - cl) / rng;
        if (pos < V3_CLOSE_IN_RANGE) return fail(r, "v3_closePosition", String.format(Locale.ROOT, "%s: close at %.0f%% of the range (need the %s %.0f%%)", side, pos * 100, dir > 0 ? "upper" : "lower", V3_CLOSE_IN_RANGE * 100));
        double body = Math.abs(cl - o) / rng * 100.0;
        if (body < V3_MIN_BODY_PCT) return fail(r, "v3_body", String.format(Locale.ROOT, "%s: body %.0f%% < %.0f%%", side, body, V3_MIN_BODY_PCT));
        if (rng > V3_MAX_RANGE_ATR * a) return fail(r, "v3_bigCandle", String.format(Locale.ROOT, "%s: candle range %.2f ATR > %.1f ATR (abnormal)", side, rng / a, V3_MAX_RANGE_ATR));
        double ext = dir * (cl - sl[L]) / a;
        if (ext > V3_MAX_EXT_ATR) return fail(r, "v3_extended", String.format(Locale.ROOT, "%s: %.2f ATR beyond EMA20 > %.1f ATR", side, ext, V3_MAX_EXT_ATR));

        r.v3 = String.format(Locale.ROOT, "4H sep %.2f%% | 1H EMA20/50 ok | 15M body %.0f%% pos %.0f%% ext %.2fATR range %.2fATR ATR %.4f%%",
                sep, body, pos * 100, ext, rng / a, a / cl * 100);
        r.dir = dir;
        r.candleOpen = b.t[L];                  // one entry per reclaim candle
        r.trigReason = String.format(Locale.ROOT, "V3 %s pullback-reclaim | signal close %.6g at %s | %s", side, cl, fmtTime(b.t[L] + FIFTEEN_MIN_MS), r.v3);

        // ---- live execution checks ----
        double dev = dir * (price - cl) / cl * 100.0;
        if (dev > V3_MAX_ENTRY_DEV_PCT) return fail(r, "v3_deviation", String.format(Locale.ROOT, "%s: live %.6g is %.2f%% worse than the signal close %.6g (max %.2f%%)", side, price, dev, cl, V3_MAX_ENTRY_DEV_PCT));
        if (priceAgeMs >= 0 && priceAgeMs > ENTRY_MAX_PRICE_AGE_MS) return fail(r, "stalePrice", "last trade is " + (priceAgeMs / 1000) + "s old");
        int end = closedEnd(s5, alignedStart(nowMs, FIVE_MIN_MS, 0L));
        if (end > 0 && Math.abs(price - s5.c[end - 1]) / s5.c[end - 1] * 100 > ENTRY_SPIKE_JUMP_PCT) return fail(r, "spike", "live price jumped more than " + ENTRY_SPIKE_JUMP_PCT + "% from the last 5M close");
        if (ENTRY_LIQUIDITY_CHECK_ENABLED) {
            double nt = avgNotional(s5, nowMs);
            if (!Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) return fail(r, "illiquid", String.format(Locale.ROOT, "avg 5M traded notional %.1f < %.1f", nt, ENTRY_MIN_AVG_5M_NOTIONAL_USDT));
        }
        r.signal = dir > 0 ? "BUY" : "SELL";
        r.code = "signal";
        r.reason = r.trigReason + String.format(Locale.ROOT, " | live %.6g (dev %.2f%%)", price, dev);
        return r;
    }

    static String ctxOfV3(Eval ev, String pair) {
        double[] me = V3_SCAN.get(pair);
        return String.format(Locale.ROOT, "MOMO V3 %s | 1H %s | %s", ev.signal, me == null ? "?" : String.format(Locale.ROOT, "%.2f%%", me[0]), ev.v3).replace("\"", "'");
    }

    static Eval fail(Eval r, String code, String reason) {
        if (r == null) return null;
        r.signal = "NO TRADE"; r.code = code; r.reason = reason;
        return r;
    }

    // Stage 1: momentum direction (OR over 15M / 1H / 4H / 24H) + 15M EMA10/20 cross in that direction
    static int momoStage1(Series5 s, double price, long nowMs, Eval r) {
        String bad = validate5m(s, nowMs);
        if (bad != null) { fail(r, "5m_" + bad.substring(0, bad.indexOf(':')), bad); return 0; }

        r.changes = momoChanges(s, price, nowMs);
        String chs = String.format("15M %.2f%% 1H %.2f%% 4H %.2f%% 24H %.2f%%", r.changes[0], r.changes[1], r.changes[2], r.changes[3]);
        int dir = momoDirection(r.changes);
        if (dir == 0) { fail(r, "momo_noMomentum", "no timeframe beyond its threshold: " + chs); return 0; }
        if (dir == 2) { fail(r, "momo_conflict", "timeframes disagree (one LONG, one SHORT): " + chs); return 0; }
        if (dir > 0 && !MOMO_ENABLE_LONG) { fail(r, "momo_longOff", "LONG disabled"); return 0; }
        if (dir < 0 && !MOMO_ENABLE_SHORT) { fail(r, "momo_shortOff", "SHORT disabled"); return 0; }
        StringBuilder hit = new StringBuilder();
        for (int k = 0; k < r.changes.length; k++)
            if (!Double.isNaN(r.changes[k]) && (dir > 0 ? r.changes[k] >= MOMO_TF_THRESHOLD[k] : r.changes[k] <= -MOMO_TF_THRESHOLD[k])) hit.append(hit.length() > 0 ? "+" : "").append(MOMO_TF_NAMES[k]);
        r.tfsHit = hit.toString();
        String side = dir > 0 ? "LONG" : "SHORT";

        long crossAt = momoEmaCross(s, nowMs, dir, r);
        if (crossAt < 0) { fail(r, "momo_15mEma", side + " momentum (" + r.tfsHit + ") but " + r.trigReason); return 0; }

        // trend-quality filter: 1H MACD histogram in the trade direction + 15M ADX not exhausted
        r.macd1h = macdHist1h(s, nowMs, dir);
        r.adx15 = adx15m(s, nowMs);
        if (MOMO_MACD_1H_FILTER_ENABLED) {
            if (Double.isNaN(r.macd1h)) { fail(r, "momo_1hMacdNoData", side + " setup but not enough 1H history for MACD"); return 0; }
            if (!(r.macd1h > MOMO_MACD_1H_MIN_PCT)) { fail(r, "momo_1hMacd", String.format("%s setup but 1H MACD histogram %.3f%% is not in the trade direction", side, r.macd1h)); return 0; }
        }
        if (MOMO_ADX_15M_FILTER_ENABLED) {
            if (Double.isNaN(r.adx15)) { fail(r, "momo_adxNoData", side + " setup but not enough 15M history for ADX"); return 0; }
            if (!(r.adx15 < MOMO_ADX_15M_MAX)) { fail(r, "momo_adx", String.format("%s setup but 15M ADX %.1f >= %.1f (trend already extended)", side, r.adx15, MOMO_ADX_15M_MAX)); return 0; }
        }

        r.candleOpen = crossAt;
        r.trigReason = String.format("%s: %s [%s] | 15M EMA%d %.6f %s EMA%d %.6f, cross at %s | 1H MACD %.3f%% | 15M ADX %.1f",
                side, chs, r.tfsHit, MOMO_EMA_FAST, r.emaFast, dir > 0 ? ">" : "<", MOMO_EMA_SLOW, r.emaSlow, fmtTime(crossAt), r.macd1h, r.adx15);
        r.code = "momo_setup";
        r.reason = r.trigReason;
        r.dir = dir;
        return dir;
    }

    // Stage 2: live price checks (fresh, no abnormal jump, liquid) -> entry
    static void momoStage2(Series5 s, double price, long priceAgeMs, long nowMs, int dir, Eval r) {
        if (!(price > 0) || Double.isInfinite(price)) { fail(r, "noPrice", "no valid price"); return; }
        boolean isLong = dir > 0;
        if (priceAgeMs >= 0 && priceAgeMs > ENTRY_MAX_PRICE_AGE_MS) { fail(r, "stalePrice", "last trade is " + (priceAgeMs / 1000) + "s old"); return; }
        int end = closedEnd(s, alignedStart(nowMs, FIVE_MIN_MS, 0L));
        if (end > 0 && Math.abs(price - s.c[end - 1]) / s.c[end - 1] * 100 > ENTRY_SPIKE_JUMP_PCT) { fail(r, "spike", "live price jumped more than " + ENTRY_SPIKE_JUMP_PCT + "% from the last close"); return; }
        if (ENTRY_LIQUIDITY_CHECK_ENABLED) {
            double nt = avgNotional(s, nowMs);
            if (!Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) { fail(r, "illiquid", String.format("avg 5M traded notional %.1f < %.1f", nt, ENTRY_MIN_AVG_5M_NOTIONAL_USDT)); return; }
        }
        r.signal = isLong ? "BUY" : "SELL";
        r.code = "signal";
        r.reason = String.format("MOMO %s | %s | live %.6f", isLong ? "LONG" : "SHORT", r.trigReason, price);
    }

    static Eval evaluateStage1(Series5 s, double price, long nowMs) {
        Eval r = new Eval();
        r.price = price;
        if (!(price > 0) || Double.isInfinite(price)) { fail(r, "noPrice", "no valid price"); return r; }
        momoStage1(s, price, nowMs, r);
        return r;
    }

    static Eval evaluateFull(Series5 s, double price, long priceAgeMs, long nowMs) {
        Eval r = evaluateStage1(s, price, nowMs);
        if (r.dir == 0) return r;
        momoStage2(s, price, priceAgeMs, nowMs, r.dir, r);
        return r;
    }

    static void logEval(String pair, Eval ev) {
        System.out.println("  [" + pair + "] " + ev.signal + " (" + ev.code + ") " + ev.reason);
    }

    static String ctxOf(Eval ev) {
        return String.format(Locale.ROOT, "MOMO %s | %s | 15M EMA%d/%d cross | MACD1H %.3f | ADX15 %.1f", ev.signal, ev.tfsHit, MOMO_EMA_FAST, MOMO_EMA_SLOW, ev.macd1h, ev.adx15).replace("\"", "'");
    }

    // =========================================================================
    // Pre-order revalidation: the full decision again with the live price + top-movers rank + market mood + market check
    // =========================================================================
    private static Revalidation revalidateBeforeOrder(String pair, boolean isLong) {
        if (BLOCK_ENABLED) return revalidateBlk(pair, isLong);
        if (SWING_ENABLED) return revalidateSwing(pair, isLong);
        if (MOMO_V3_ENABLED) return revalidateV3(pair, isLong);
        Revalidation rv = new Revalidation();
        long now = System.currentTimeMillis();
        Series5 s = getSeries(pair, now);
        double[] lp = getLastTradeInfo(pair);
        rv.price = lp[0];
        Eval ev;
        if (s == null) { ev = new Eval(); fail(ev, "noData", "no fresh 5M data"); }
        else ev = evaluateFull(s, rv.price, (long) lp[1], System.currentTimeMillis());
        String want = isLong ? "BUY" : "SELL";
        rv.reason = ev.signal.equals(want) ? null : "pre-order revalidation: now " + ev.signal + " - " + ev.reason;
        if (rv.reason == null && s != null) {
            momoRecord(pair, s, now);
            String rp = momoRankProblem(pair, isLong ? 1 : -1, now, COINS_TO_TRADE.length);
            if (rp != null) rv.reason = "pre-order " + rp;
        }
        if (rv.reason == null) {
            String mp = moodProblem(isLong ? 1 : -1, now, COINS_TO_TRADE.length);
            if (mp != null) rv.reason = "pre-order " + mp;
        }
        if (rv.reason == null) {
            String m = marketSafetyReason(pair, isLong);
            if (m != null) rv.reason = "pre-order market check: " + m;
        }
        System.out.println("  [REVALIDATE] " + pair + " " + want + " price=" + rv.price + " | -> "
                + (rv.reason == null ? "PASS (order allowed)" : "FAIL (no order): " + rv.reason));
        if (rv.reason != null) logEval(pair, ev);
        return rv;
    }


    // V3: the full V3 decision again on FRESH candles + live price, candidate still active, then the order-book check
    // ---------------- SWING helpers (Wilder RMA seeded with the first value) ----------------
    static double[] swRma(double[] x, int p) { double[] e = new double[x.length]; if (x.length == 0) return e; e[0] = x[0]; for (int i = 1; i < x.length; i++) e[i] = (e[i - 1] * (p - 1) + x[i]) / p; return e; }
    static double[] swTr(double[] h, double[] l, double[] c) { int n = c.length; double[] t = new double[n]; if (n == 0) return t; t[0] = h[0] - l[0];
        for (int i = 1; i < n; i++) t[i] = Math.max(h[i] - l[i], Math.max(Math.abs(h[i] - c[i - 1]), Math.abs(l[i] - c[i - 1]))); return t; }
    static int[] swSupertrend(double[] h, double[] l, double[] c, int p, double m) {
        int n = c.length; double[] a = swRma(swTr(h, l, c), p); double[] up = new double[n], dn = new double[n]; int[] d = new int[n];
        for (int i = 0; i < n; i++) { double hl = (h[i] + l[i]) / 2, bu = hl - m * a[i], bd = hl + m * a[i];
            if (i == 0) { up[i] = bu; dn[i] = bd; d[i] = 1; continue; }
            up[i] = c[i - 1] > up[i - 1] ? Math.max(bu, up[i - 1]) : bu;
            dn[i] = c[i - 1] < dn[i - 1] ? Math.min(bd, dn[i - 1]) : bd;
            if (d[i - 1] < 0 && c[i] > dn[i - 1]) d[i] = 1; else if (d[i - 1] > 0 && c[i] < up[i - 1]) d[i] = -1; else d[i] = d[i - 1]; }
        return d; }
    static double[] swAdx(double[] h, double[] l, double[] c, int p) {
        int n = c.length; double[] pdm = new double[n], mdm = new double[n];
        for (int i = 1; i < n; i++) { double u = h[i] - h[i - 1], dd = l[i - 1] - l[i]; if (u > dd && u > 0) pdm[i] = u; if (dd > u && dd > 0) mdm[i] = dd; }
        double[] a = swRma(swTr(h, l, c), p), P = swRma(pdm, p), M = swRma(mdm, p), dx = new double[n];
        for (int i = 0; i < n; i++) if (a[i] > 0) { double pi = 100 * P[i] / a[i], mi = 100 * M[i] / a[i]; if (pi + mi > 0) dx[i] = 100 * Math.abs(pi - mi) / (pi + mi); }
        return swRma(dx, p); }

    // Full SWING decision. dir is derived from the 4H bias. price / priceAgeMs = live (pass priceAgeMs < 0 when unknown)
    static Eval swingEvaluate(Series5 s5, Series5 s1h, double price, long priceAgeMs, long nowMs) {
        Eval r = new Eval(); r.price = price;
        if (!(price > 0) || Double.isInfinite(price)) return fail(r, "noPrice", "no valid price");
        if (s1h == null || s1h.n == 0) return fail(r, "sw_no1h", "no 1H history");
        long cur1 = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        if (nowMs - cur1 > SWING_ENTRY_WINDOW_MS) return fail(r, "sw_window", "outside the entry window after the 1H close");
        long cur4 = alignedStart(nowMs, FOUR_HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b4 = aggComplete(s1h, HOUR_MS, FOUR_HOUR_MS, cur4);
        if (b4.n < SWING_4H_MIN_CANDLES || b4.t[b4.n - 1] != cur4 - FOUR_HOUR_MS) return fail(r, "sw_4hHistory", "not enough completed 4H candles (" + b4.n + ")");
        double[] h4 = Arrays.copyOf(b4.h, b4.n), l4 = Arrays.copyOf(b4.l, b4.n), c4 = Arrays.copyOf(b4.c, b4.n);
        int K = b4.n - 1;
        double e50 = emaSeries(c4, 50)[K], e200 = emaSeries(c4, 200)[K]; int st4 = swSupertrend(h4, l4, c4, SWING_ST_PERIOD, SWING_ST_MULT)[K];
        int dir = (e50 > e200 && st4 > 0) ? 1 : (e50 < e200 && st4 < 0) ? -1 : 0;
        if (dir == 0) return fail(r, "sw_4hBias", "4H EMA50/200 and Supertrend disagree - no bias");
        String side = dir > 0 ? "LONG" : "SHORT";
        Bars b1 = aggComplete(s1h, HOUR_MS, HOUR_MS, cur1);
        if (b1.n < 200 || b1.t[b1.n - 1] != cur1 - HOUR_MS) return fail(r, "sw_1hHistory", "last completed 1H candle missing (" + b1.n + ")");
        int L = b1.n - 1;
        double[] h1 = Arrays.copyOf(b1.h, b1.n), l1 = Arrays.copyOf(b1.l, b1.n), c1 = Arrays.copyOf(b1.c, b1.n);
        double e9 = emaSeries(c1, 9)[L], e21 = emaSeries(c1, 21)[L];
        int st1 = swSupertrend(h1, l1, c1, SWING_ST_PERIOD, SWING_ST_MULT)[L];
        double adx = swAdx(h1, l1, c1, 14)[L];
        double o = b1.o[L], hi = h1[L], lo = l1[L], cl = c1[L];
        r.emaFast = e9; r.emaSlow = e21; r.adx15 = adx;
        if (dir > 0 ? !(e9 > e21) : !(e9 < e21)) return fail(r, "sw_1hEma", side + ": 1H EMA9/21 against the bias");
        if (st1 != dir) return fail(r, "sw_1hST", side + ": 1H Supertrend against the bias");
        if (!(adx > SWING_ADX_MIN)) return fail(r, "sw_adx", String.format(Locale.ROOT, "%s: 1H ADX %.1f <= %.1f", side, adx, SWING_ADX_MIN));
        boolean pb = dir > 0 ? (lo <= e21 && cl > e9 && cl > o) : (hi >= e21 && cl < e9 && cl < o);
        if (!pb) return fail(r, "sw_noPullback", side + ": last 1H candle is not a pullback to EMA21 + reclaim of EMA9");
        r.dir = dir; r.candleOpen = b1.t[L];
        r.v3 = String.format(Locale.ROOT, "SWING %s | 4H EMA50/200 %.6g/%.6g ST %d | 1H EMA9/21 %.6g/%.6g ST %d ADX %.1f | 1H close %.6g", side, e50, e200, st4, e9, e21, st1, adx, cl);
        r.trigReason = r.v3;
        double dev = dir * (price - cl) / cl * 100.0;
        if (dev > SWING_MAX_ENTRY_DEV_PCT) return fail(r, "sw_deviation", String.format(Locale.ROOT, "%s: live %.6g is %.2f%% worse than the 1H close", side, price, dev));
        if (priceAgeMs >= 0 && priceAgeMs > ENTRY_MAX_PRICE_AGE_MS) return fail(r, "stalePrice", "last trade is " + (priceAgeMs / 1000) + "s old");
        if (s5 != null && s5.n > 0) {
            int end = closedEnd(s5, alignedStart(nowMs, FIVE_MIN_MS, 0L));
            if (end > 0 && Math.abs(price - s5.c[end - 1]) / s5.c[end - 1] * 100 > ENTRY_SPIKE_JUMP_PCT) return fail(r, "spike", "live price jumped more than " + ENTRY_SPIKE_JUMP_PCT + "% from the last 5M close");
            if (ENTRY_LIQUIDITY_CHECK_ENABLED) { double nt = avgNotional(s5, nowMs); if (!Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) return fail(r, "illiquid", "avg 5M notional too low"); }
        }
        r.signal = dir > 0 ? "BUY" : "SELL"; r.code = "signal";
        r.reason = r.trigReason + String.format(Locale.ROOT, " | live %.6g (dev %.2f%%)", price, dev);
        return r;
    }

    // ---------------- BLOCK SCORE entry ----------------
    // ---- fast pre-filter: 4H direction + the 1H-only blocks from the cached 1H history (no 5M request).
    //      Returns null = go on with the full evaluation, otherwise the reject code. Also records the 1H change for B5.
    static final Map<String, Long> BLK_DONE = new ConcurrentHashMap<>();   // pair -> 15M candle already fully rejected
    static String blkPrefilter(String pair, Series5 s1h, long nowMs) {
        if (s1h == null || s1h.n == 0) return null;
        if (BLK_V2_ENABLED) {
            long c1 = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
            Bars b = aggComplete(s1h, HOUR_MS, HOUR_MS, c1);
            if (b.n < 60 || b.t[b.n - 1] != c1 - HOUR_MS) return null;
            int L = b.n - 1;
            if (b.c[L - 1] > 0) V3_SCAN.put(pair, new double[]{(b.c[L] - b.c[L - 1]) / b.c[L - 1] * 100.0, b.t[L]});
            return blk2Dir1h(b) == 0 ? "blk2_1hBias" : null;
        }
        long cur1 = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS), cur4 = alignedStart(nowMs, FOUR_HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b4 = aggComplete(s1h, HOUR_MS, FOUR_HOUR_MS, cur4);
        if (b4.n < 200 || b4.t[b4.n - 1] != cur4 - FOUR_HOUR_MS) return null;           // let the full check report it
        Bars b1 = aggComplete(s1h, HOUR_MS, HOUR_MS, cur1);
        if (b1.n < 200 || b1.t[b1.n - 1] != cur1 - HOUR_MS) return null;
        int L1 = b1.n - 1;
        if (b1.c[L1 - 1] > 0) V3_SCAN.put(pair, new double[]{(b1.c[L1] - b1.c[L1 - 1]) / b1.c[L1 - 1] * 100.0, b1.t[L1]});
        double[] h4 = Arrays.copyOf(b4.h, b4.n), l4 = Arrays.copyOf(b4.l, b4.n), c4 = Arrays.copyOf(b4.c, b4.n);
        int K = b4.n - 1;
        double e50 = blkEma(c4, 50)[K], e200 = blkEma(c4, 200)[K]; int st4 = swSupertrend(h4, l4, c4, 10, 3.0)[K];
        int dir = (e50 > e200 && st4 > 0) ? 1 : (e50 < e200 && st4 < 0) ? -1 : 0;
        if (dir == 0) return "blk_4hBias";
        double[] h1 = Arrays.copyOf(b1.h, b1.n), l1 = Arrays.copyOf(b1.l, b1.n), c1 = Arrays.copyOf(b1.c, b1.n);
        double e9 = blkEma(c1, 9)[L1], e21 = blkEma(c1, 21)[L1]; int st1 = swSupertrend(h1, l1, c1, 10, 3.0)[L1];
        double adx = swAdx(h1, l1, c1, 14)[L1];
        double[] m12 = blkEma(c1, 12), m26 = blkEma(c1, 26), md = new double[c1.length];
        for (int i = 0; i < c1.length; i++) md[i] = m12[i] - m26[i];
        double hist = md[L1] - blkEma(md, 9)[L1];
        boolean p1 = (dir > 0 ? e9 > e21 : e9 < e21) && st1 == dir, p2 = adx > BLK_ADX_MIN;
        boolean p3 = dir > 0 ? (l1[L1] <= e21 && c1[L1] > e9 && c1[L1] > b1.o[L1]) : (h1[L1] >= e21 && c1[L1] < e9 && c1[L1] < b1.o[L1]);
        boolean p7 = dir * hist > 0;
        boolean[][] blk = {{BLK_B1_ON, BLK_B1_REQUIRED, p1}, {BLK_B2_ON, BLK_B2_REQUIRED, p2}, {BLK_B3_ON, BLK_B3_REQUIRED, p3}, {BLK_B7_ON, BLK_B7_REQUIRED, p7}};
        int enabled = 0, pass = 0;
        for (boolean[] x : blk) if (x[0]) { enabled++; if (x[2]) pass++; else if (x[1]) return "blk_required"; }
        int rest = (BLK_B4_ON ? 1 : 0) + (BLK_B5_ON ? 1 : 0) + (BLK_B6_ON ? 1 : 0) + (BLK_B8_ON ? 1 : 0) + (BLK_B9_ON ? 1 : 0);   // 15M / ranking blocks: best case all pass
        enabled += rest;
        if (pass + rest < Math.min(BLK_MIN_SCORE, enabled)) return "blk_score";
        return null;
    }

    static double[] blkRsi(double[] c, int p) { int n = c.length; double[] u = new double[n], d = new double[n];
        for (int i = 1; i < n; i++) { double x = c[i] - c[i - 1]; if (x > 0) u[i] = x; else d[i] = -x; }
        double[] U = swRma(u, p), D = swRma(d, p), r = new double[n];
        for (int i = 0; i < n; i++) r[i] = D[i] == 0 ? 100 : 100 - 100 / (1 + U[i] / D[i]); return r; }
    static double[] blkEma(double[] x, int p) { double[] e = new double[x.length]; if (x.length == 0) return e; double k = 2.0 / (p + 1); e[0] = x[0];
        for (int i = 1; i < x.length; i++) e[i] = x[i] * k + e[i - 1] * (1 - k); return e; }

    // top mover rank of the last completed 1H change (uses the V3 scanner table V3_SCAN), +1 / -1 / 0
    static int blkTopMover(String pair, long nowMs) {
        double[] me = V3_SCAN.get(pair);
        long hs = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS) - HOUR_MS;
        if (me == null || (long) me[1] != hs) return 0;
        int up = 1, dn = 1, cnt = 0;
        for (double[] v : V3_SCAN.values()) { if ((long) v[1] != hs) continue; cnt++; if (v[0] > me[0]) up++; if (v[0] < me[0]) dn++; }
        if (cnt < Math.ceil(COINS_TO_TRADE.length * MOMO_MIN_SCANNED_FRACTION)) return 0;   // ranking still warming up this hour
        if (me[0] >= V3_MIN_1H_CHANGE && up <= BLK_TOP_N) return 1;
        if (me[0] <= -V3_MIN_1H_CHANGE && dn <= BLK_TOP_N) return -1;
        return 0;
    }

    // 1H direction for V2: EMA9/21 + Supertrend agree and ADX > min. +1 / -1 / 0
    static int blk2Dir1h(Bars b) {
        int L = b.n - 1;
        double[] h = Arrays.copyOf(b.h, b.n), l = Arrays.copyOf(b.l, b.n), c = Arrays.copyOf(b.c, b.n);
        double e9 = blkEma(c, 9)[L], e21 = blkEma(c, 21)[L]; int st = swSupertrend(h, l, c, 10, 3.0)[L];
        double adx = swAdx(h, l, c, 14)[L];
        if (!(adx > BLK2_1H_ADX_MIN)) return 0;
        return (e9 > e21 && st > 0) ? 1 : (e9 < e21 && st < 0) ? -1 : 0;
    }

    static Eval blk2Evaluate(String pair, Series5 s5, Series5 s1h, double price, long priceAgeMs, long nowMs) {
        Eval r = new Eval(); r.price = price;
        if (!(price > 0) || Double.isInfinite(price)) return fail(r, "noPrice", "no valid price");
        String bad = validate5m(s5, nowMs);
        if (bad != null) return fail(r, "5m_" + bad.substring(0, bad.indexOf(':')), bad);
        if (s1h == null || s1h.n == 0) return fail(r, "blk_no1h", "no 1H history");
        long cur5 = alignedStart(nowMs, FIVE_MIN_MS, 0L);
        if (nowMs - cur5 > BLK2_ENTRY_WINDOW_MS) return fail(r, "blk_window", "outside the entry window after the 5M close");
        // ---- 1H direction ----
        long cur1 = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b1 = aggComplete(s1h, HOUR_MS, HOUR_MS, cur1);
        if (b1.n < 60 || b1.t[b1.n - 1] != cur1 - HOUR_MS) return fail(r, "blk_1hHistory", "last completed 1H candle missing (" + b1.n + ")");
        int dir = blk2Dir1h(b1);
        if (dir == 0) return fail(r, "blk2_1hBias", "1H EMA9/21, Supertrend, ADX>" + BLK2_1H_ADX_MIN + " - no clear direction");
        String side = dir > 0 ? "LONG" : "SHORT";
        // ---- 15M setup (last CLOSED 15M candle) ----
        long cur15 = alignedStart(nowMs, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS);
        Bars b = aggComplete(s5, FIFTEEN_MIN_MS, cur15);
        if (b.n < 60 || b.t[b.n - 1] != cur15 - FIFTEEN_MIN_MS) return fail(r, "blk_15mHistory", "last completed 15M candle missing (" + b.n + ")");
        int L = b.n - 1;
        double[] h15 = Arrays.copyOf(b.h, b.n), l15 = Arrays.copyOf(b.l, b.n), c15 = Arrays.copyOf(b.c, b.n);
        double[] e9 = blkEma(c15, 9), e21 = blkEma(c15, 21), e10 = blkEma(c15, 10), e20 = blkEma(c15, 20);
        double adx15 = swAdx(h15, l15, c15, 14)[L], rsi = blkRsi(c15, 14)[L];
        double[] m12 = blkEma(c15, 12), m26 = blkEma(c15, 26), md = new double[b.n];
        for (int i = 0; i < b.n; i++) md[i] = m12[i] - m26[i];
        double hist = md[L] - blkEma(md, 9)[L];
        double o = b.o[L], hi = b.h[L], lo = b.l[L], cl = b.c[L];
        double[] v15 = new double[b.n]; boolean volOk = true;
        for (int k = 0; k < b.n; k++) { double sum = 0; int cnt = 0;
            for (int i = 0; i < s5.n; i++) if (s5.t[i] >= b.t[k] && s5.t[i] < b.t[k] + FIFTEEN_MIN_MS) { if (s5.v[i] < 0) volOk = false; sum += s5.v[i]; cnt++; }
            v15[k] = cnt == 3 ? sum : Double.NaN; }
        double vavg = 0; int vc = 0; for (int k = Math.max(0, L - 20); k < L; k++) if (!Double.isNaN(v15[k])) { vavg += v15[k]; vc++; }
        vavg = vc > 0 ? vavg / vc : Double.NaN;
        int lastCross = -999;
        for (int i = 1; i <= L; i++) { int a = (int) Math.signum(e10[i] - e20[i]), p = (int) Math.signum(e10[i - 1] - e20[i - 1]); if (a != p && a == dir) lastCross = i; }
        boolean[] pass = new boolean[9];
        pass[0] = dir > 0 ? e9[L] > e21[L] : e9[L] < e21[L];
        pass[1] = adx15 > BLK2_15M_ADX_MIN;
        pass[2] = dir > 0 ? (lo <= e21[L] && cl > e21[L] && cl > o) : (hi >= e21[L] && cl < e21[L] && cl < o);
        pass[3] = dir > 0 ? (lo <= e10[L] && cl > e10[L] && cl > o) : (hi >= e10[L] && cl < e10[L] && cl < o);
        pass[4] = BLK_B5_ON && blkTopMover(pair, nowMs) == dir;
        pass[5] = (dir > 0 ? e10[L] > e20[L] : e10[L] < e20[L]) && L - lastCross <= BLK2_CROSS_LOOKBACK;
        pass[6] = dir * hist > 0;
        pass[7] = dir > 0 ? (rsi >= BLK2_RSI_LONG_MIN && rsi <= BLK2_RSI_LONG_MAX) : (rsi >= BLK2_RSI_SHORT_MIN && rsi <= BLK2_RSI_SHORT_MAX);
        pass[8] = volOk && !Double.isNaN(vavg) && !Double.isNaN(v15[L]) && v15[L] >= BLK_VOL_RATIO * vavg;
        int score = 0; StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9; i++) if (pass[i]) { score++; sb.append("B").append(i + 1).append(' '); }
        r.dir = dir; r.emaFast = e10[L]; r.emaSlow = e20[L]; r.adx15 = adx15;
        String setup = String.format(Locale.ROOT, "BLOCK-V2 %s score %d/9 [%s] | 15M ADX %.1f RSI %.1f MACD %.3g", side, score, sb.toString().trim(), adx15, rsi, hist);
        r.v3 = setup; r.trigReason = setup;
        if (BLK2_B1_REQUIRED && !pass[0]) return fail(r, "blk2_required", setup + " | mandatory B1 failed");
        if (BLK2_B4_REQUIRED && !pass[3]) return fail(r, "blk2_required", setup + " | mandatory B4 failed");
        if (BLK2_B9_REQUIRED && !pass[8]) return fail(r, "blk2_required", setup + " | mandatory B9 failed");
        if (score < BLK2_MIN_SCORE) return fail(r, "blk2_score", setup + " < min " + BLK2_MIN_SCORE);
        // ---- 5M trigger (last CLOSED 5M candle) ----
        int end = closedEnd(s5, cur5);
        if (end < 60 || s5.t[end - 1] != cur5 - FIVE_MIN_MS) return fail(r, "blk2_5mHistory", "last closed 5M candle missing");
        double[] c5 = Arrays.copyOf(s5.c, end);
        double[] f9 = blkEma(c5, 9), f21 = blkEma(c5, 21);
        int K = end - 1;
        boolean crossed = dir > 0 ? (f9[K] > f21[K] && f9[K - 1] <= f21[K - 1]) : (f9[K] < f21[K] && f9[K - 1] >= f21[K - 1]);
        boolean candleOk = dir > 0 ? s5.c[K] > s5.o[K] : s5.c[K] < s5.o[K];
        double va = 0; int vn = 0; boolean v5ok = s5.v[K] >= 0;
        for (int i = Math.max(0, K - 20); i < K; i++) { if (s5.v[i] < 0) v5ok = false; va += s5.v[i]; vn++; }
        boolean volTrig = v5ok && vn > 0 && s5.v[K] >= BLK2_5M_VOL_RATIO * va / vn;
        double ext = Math.abs(s5.c[K] - f21[K]) / f21[K] * 100.0;
        r.candleOpen = s5.t[K];
        r.v3 = setup + String.format(Locale.ROOT, " | 5M cross=%s candle=%s vol=%s ext=%.2f%% close %.6g", crossed, candleOk, volTrig, ext, s5.c[K]);
        r.trigReason = r.v3;
        if (!crossed) return fail(r, "blk2_no5mCross", r.v3);
        if (!candleOk) return fail(r, "blk2_5mCandle", r.v3);
        if (!volTrig) return fail(r, "blk2_5mVolume", r.v3);
        if (ext > BLK2_5M_MAX_EXT_PCT) return fail(r, "blk2_extended", r.v3);
        double dev = dir * (price - s5.c[K]) / s5.c[K] * 100.0;
        if (dev > BLK2_MAX_DEV_PCT) return fail(r, "blk_deviation", String.format(Locale.ROOT, "%s: live %.6g is %.2f%% worse than the 5M close", side, price, dev));
        if (priceAgeMs >= 0 && priceAgeMs > ENTRY_MAX_PRICE_AGE_MS) return fail(r, "stalePrice", "last trade is " + (priceAgeMs / 1000) + "s old");
        if (Math.abs(price - s5.c[K]) / s5.c[K] * 100 > ENTRY_SPIKE_JUMP_PCT) return fail(r, "spike", "live price jumped more than " + ENTRY_SPIKE_JUMP_PCT + "% from the last 5M close");
        if (ENTRY_LIQUIDITY_CHECK_ENABLED) { double nt = avgNotional(s5, nowMs); if (!Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) return fail(r, "illiquid", "avg 5M notional too low"); }
        r.signal = dir > 0 ? "BUY" : "SELL"; r.code = "signal";
        r.reason = r.v3 + String.format(Locale.ROOT, " | live %.6g (dev %.2f%%)", price, dev);
        return r;
    }

    // 5M EMA9/21 direction of the last closed 5M candle (+1 / -1 / 0), for the V2 early exit
    static int blk2Cross5m(Series5 s5, long nowMs) {
        int end = closedEnd(s5, alignedStart(nowMs, FIVE_MIN_MS, 0L));
        if (end < 30) return 0;
        double[] c = Arrays.copyOf(s5.c, end); double a = blkEma(c, 9)[end - 1], b = blkEma(c, 21)[end - 1];
        return a > b ? 1 : a < b ? -1 : 0;
    }

    static Eval blkEvaluate(String pair, Series5 s5, Series5 s1h, double price, long priceAgeMs, long nowMs) {
        if (BLK_V2_ENABLED) return blk2Evaluate(pair, s5, s1h, price, priceAgeMs, nowMs);
        Eval r = new Eval(); r.price = price;
        if (!(price > 0) || Double.isInfinite(price)) return fail(r, "noPrice", "no valid price");
        String bad = validate5m(s5, nowMs);
        if (bad != null) return fail(r, "5m_" + bad.substring(0, bad.indexOf(':')), bad);
        if (s1h == null || s1h.n == 0) return fail(r, "blk_no1h", "no 1H history");
        long cur15 = alignedStart(nowMs, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS);
        if (nowMs - cur15 > BLK_ENTRY_WINDOW_MS) return fail(r, "blk_window", "outside the entry window after the 15M close");
        // ---- direction: 4H bias ----
        long cur4 = alignedStart(nowMs, FOUR_HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b4 = aggComplete(s1h, HOUR_MS, FOUR_HOUR_MS, cur4);
        if (b4.n < 200 || b4.t[b4.n - 1] != cur4 - FOUR_HOUR_MS) return fail(r, "blk_4hHistory", "not enough completed 4H candles (" + b4.n + ")");
        double[] h4 = Arrays.copyOf(b4.h, b4.n), l4 = Arrays.copyOf(b4.l, b4.n), c4 = Arrays.copyOf(b4.c, b4.n);
        int K = b4.n - 1;
        double e50 = blkEma(c4, 50)[K], e200 = blkEma(c4, 200)[K]; int st4 = swSupertrend(h4, l4, c4, 10, 3.0)[K];
        int dir = (e50 > e200 && st4 > 0) ? 1 : (e50 < e200 && st4 < 0) ? -1 : 0;
        if (dir == 0) return fail(r, "blk_4hBias", "4H EMA50/200 and Supertrend disagree - no direction");
        String side = dir > 0 ? "LONG" : "SHORT";
        // ---- 1H ----
        long cur1 = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        Bars b1 = aggComplete(s1h, HOUR_MS, HOUR_MS, cur1);
        if (b1.n < 200 || b1.t[b1.n - 1] != cur1 - HOUR_MS) return fail(r, "blk_1hHistory", "last completed 1H candle missing (" + b1.n + ")");
        int L1 = b1.n - 1;
        double[] h1 = Arrays.copyOf(b1.h, b1.n), l1 = Arrays.copyOf(b1.l, b1.n), c1 = Arrays.copyOf(b1.c, b1.n);
        double e9 = blkEma(c1, 9)[L1], e21 = blkEma(c1, 21)[L1]; int st1 = swSupertrend(h1, l1, c1, 10, 3.0)[L1];
        double adx = swAdx(h1, l1, c1, 14)[L1];
        double[] m12 = blkEma(c1, 12), m26 = blkEma(c1, 26), md = new double[c1.length];
        for (int i = 0; i < c1.length; i++) md[i] = m12[i] - m26[i];
        double hist = md[L1] - blkEma(md, 9)[L1];
        // ---- 15M (built from the 5M series) ----
        Bars b = aggComplete(s5, FIFTEEN_MIN_MS, cur15);
        if (b.n < 60 || b.t[b.n - 1] != cur15 - FIFTEEN_MIN_MS) return fail(r, "blk_15mHistory", "last completed 15M candle missing (" + b.n + ")");
        int L = b.n - 1;
        double[] c15 = Arrays.copyOf(b.c, b.n);
        double[] e10 = blkEma(c15, 10), e20 = blkEma(c15, 20); double rsi = blkRsi(c15, 14)[L];
        double o = b.o[L], hi = b.h[L], lo = b.l[L], cl = b.c[L];
        // 15M volumes from the 5M candles
        double[] v15 = new double[b.n]; boolean volOk = true;
        for (int k = 0; k < b.n; k++) { double sum = 0; int cnt = 0;
            for (int i = 0; i < s5.n; i++) if (s5.t[i] >= b.t[k] && s5.t[i] < b.t[k] + FIFTEEN_MIN_MS) { if (s5.v[i] < 0) { volOk = false; } sum += s5.v[i]; cnt++; }
            v15[k] = cnt == 3 ? sum : Double.NaN; }
        double vavg = 0; int vc = 0; for (int k = Math.max(0, L - 20); k < L; k++) if (!Double.isNaN(v15[k])) { vavg += v15[k]; vc++; }
        vavg = vc > 0 ? vavg / vc : Double.NaN;
        int lastCross = -999;
        for (int i = 1; i <= L; i++) { int a = (int) Math.signum(e10[i] - e20[i]), p = (int) Math.signum(e10[i - 1] - e20[i - 1]); if (a != p && a != 0) lastCross = i; }
        boolean sideOk = dir > 0 ? e10[L] > e20[L] : e10[L] < e20[L];
        boolean[] on = {BLK_B1_ON, BLK_B2_ON, BLK_B3_ON, BLK_B4_ON, BLK_B5_ON, BLK_B6_ON, BLK_B7_ON, BLK_B8_ON, BLK_B9_ON};
        boolean[] req = {BLK_B1_REQUIRED, BLK_B2_REQUIRED, BLK_B3_REQUIRED, BLK_B4_REQUIRED, BLK_B5_REQUIRED, BLK_B6_REQUIRED, BLK_B7_REQUIRED, BLK_B8_REQUIRED, BLK_B9_REQUIRED};
        boolean[] pass = new boolean[9];
        pass[0] = (dir > 0 ? e9 > e21 : e9 < e21) && st1 == dir;
        pass[1] = adx > BLK_ADX_MIN;
        pass[2] = dir > 0 ? (l1[L1] <= e21 && c1[L1] > e9 && c1[L1] > b1.o[L1]) : (h1[L1] >= e21 && c1[L1] < e9 && c1[L1] < b1.o[L1]);
        pass[3] = sideOk && (dir > 0 ? (lo <= e10[L] && cl > e10[L] && cl > o) : (hi >= e10[L] && cl < e10[L] && cl < o));
        pass[4] = on[4] && blkTopMover(pair, nowMs) == dir;
        pass[5] = sideOk && L - lastCross <= BLK_CROSS_LOOKBACK;
        pass[6] = dir * hist > 0;
        pass[7] = dir > 0 ? rsi < 70 : rsi > 30;
        pass[8] = volOk && !Double.isNaN(vavg) && !Double.isNaN(v15[L]) && v15[L] >= BLK_VOL_RATIO * vavg;
        int score = 0, enabled = 0; StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            if (!on[i]) continue;
            enabled++;
            if (pass[i]) { score++; sb.append("B").append(i + 1).append(' '); }
            else if (req[i]) return fail(r, "blk_required", side + ": required block B" + (i + 1) + " failed");
        }
        r.dir = dir; r.candleOpen = b.t[L]; r.emaFast = e10[L]; r.emaSlow = e20[L]; r.adx15 = adx;
        r.v3 = String.format(Locale.ROOT, "BLOCK %s score %d/%d [%s] | 4H EMA50/200 %.6g/%.6g | 1H ADX %.1f MACD %.3g | 15M RSI %.1f close %.6g",
                side, score, enabled, sb.toString().trim(), e50, e200, adx, hist, rsi, cl);
        r.trigReason = r.v3;
        if (score < Math.min(BLK_MIN_SCORE, enabled)) return fail(r, "blk_score", r.v3 + " < min " + BLK_MIN_SCORE);
        double dev = dir * (price - cl) / cl * 100.0;
        if (dev > BLK_MAX_ENTRY_DEV_PCT) return fail(r, "blk_deviation", String.format(Locale.ROOT, "%s: live %.6g is %.2f%% worse than the 15M close", side, price, dev));
        if (priceAgeMs >= 0 && priceAgeMs > ENTRY_MAX_PRICE_AGE_MS) return fail(r, "stalePrice", "last trade is " + (priceAgeMs / 1000) + "s old");
        int end = closedEnd(s5, alignedStart(nowMs, FIVE_MIN_MS, 0L));
        if (end > 0 && Math.abs(price - s5.c[end - 1]) / s5.c[end - 1] * 100 > ENTRY_SPIKE_JUMP_PCT) return fail(r, "spike", "live price jumped more than " + ENTRY_SPIKE_JUMP_PCT + "% from the last 5M close");
        if (ENTRY_LIQUIDITY_CHECK_ENABLED) { double nt = avgNotional(s5, nowMs); if (!Double.isNaN(nt) && nt < ENTRY_MIN_AVG_5M_NOTIONAL_USDT) return fail(r, "illiquid", "avg 5M notional too low"); }
        r.signal = dir > 0 ? "BUY" : "SELL"; r.code = "signal";
        r.reason = r.v3 + String.format(Locale.ROOT, " | live %.6g (dev %.2f%%)", price, dev);
        return r;
    }

    private static Revalidation revalidateBlk(String pair, boolean isLong) {
        Revalidation rv = new Revalidation();
        long now = System.currentTimeMillis();
        Series5 s = getSeries(pair, now); Series5 h1 = getHistory1h(pair, now);
        double[] lp = getLastTradeInfo(pair); rv.price = lp[0];
        Eval ev = s == null ? fail(new Eval(), "noData", "no fresh 5M data") : blkEvaluate(pair, s, h1, rv.price, (long) lp[1], now);
        String want = isLong ? "BUY" : "SELL";
        rv.reason = ev.signal.equals(want) ? null : "pre-order revalidation: now " + ev.signal + " - " + ev.reason;
        if (rv.reason == null) { String lim = positionLimitReason(isLong); if (lim != null) rv.reason = "pre-order " + lim; }
        if (rv.reason == null) { String m = marketSafetyReason(pair, isLong); if (m != null) rv.reason = "pre-order market check: " + m; }
        System.out.println("  [REVALIDATE-BLOCK] " + pair + " " + want + " price=" + rv.price + " | -> " + (rv.reason == null ? "PASS (order allowed)" : "FAIL (no order): " + rv.reason));
        return rv;
    }

    // ---------------- LONG / SHORT position limit ----------------
    // {long count, short count} of the currently open positions (exchange in LIVE, paper trades in PAPER). null = unknown (API failure)
    static int[] openLongShort() {
        int lo = 0, sh = 0;
        if (LIVE_TRADING_ENABLED) {
            Map<String, JSONObject> m = getOpenPositionsMapCached(POSITIONS_CACHE_MS);
            if (m == null) return null;
            for (Map.Entry<String, JSONObject> en : m.entrySet()) {
                double q = en.getValue().optDouble("active_pos", 0);
                if (q > 0) lo++; else if (q < 0) sh++;
                else { TradeInfo t = tradeState.get(en.getKey()); if (t != null) { if (t.isLong) lo++; else sh++; } }
            }
        } else {
            for (PaperTrade p : paperTrades.values()) { if (p.isLong) lo++; else sh++; }
        }
        return new int[]{lo, sh};
    }
    // null = a new position of this side is allowed
    static String positionLimitReason(boolean isLong) {
        if (!POSITION_LIMIT_ENABLED) return null;
        int[] c = openLongShort();
        if (c == null) return "position limit: positions API failed - cannot count LONG / SHORT";
        return positionLimitCheck(isLong, c[0], c[1]);
    }
    static String positionLimitCheck(boolean isLong, int longs, int shorts) {
        if (longs + shorts >= MAX_TOTAL_POSITIONS) return "position limit: " + (longs + shorts) + " open >= MAX_TOTAL_POSITIONS " + MAX_TOTAL_POSITIONS;
        if (isLong && longs >= MAX_LONG_POSITIONS) return "position limit: " + longs + " LONG open >= MAX_LONG_POSITIONS " + MAX_LONG_POSITIONS;
        if (!isLong && shorts >= MAX_SHORT_POSITIONS) return "position limit: " + shorts + " SHORT open >= MAX_SHORT_POSITIONS " + MAX_SHORT_POSITIONS;
        return null;
    }

    private static Revalidation revalidateSwing(String pair, boolean isLong) {
        Revalidation rv = new Revalidation();
        long now = System.currentTimeMillis();
        Series5 s = getSeries(pair, now); Series5 h1 = getHistory1h(pair, now);
        double[] lp = getLastTradeInfo(pair); rv.price = lp[0];
        Eval ev = swingEvaluate(s, h1, rv.price, (long) lp[1], now);
        String want = isLong ? "BUY" : "SELL";
        rv.reason = ev.signal.equals(want) ? null : "pre-order revalidation: now " + ev.signal + " - " + ev.reason;
        if (rv.reason == null) { String m = marketSafetyReason(pair, isLong); if (m != null) rv.reason = "pre-order market check: " + m; }
        System.out.println("  [REVALIDATE-SWING] " + pair + " " + want + " price=" + rv.price + " | -> " + (rv.reason == null ? "PASS (order allowed)" : "FAIL (no order): " + rv.reason));
        return rv;
    }

    private static Revalidation revalidateV3(String pair, boolean isLong) {
        Revalidation rv = new Revalidation();
        long now = System.currentTimeMillis();
        int dir = isLong ? 1 : -1;
        Series5 s = getSeries(pair, now);
        Series5 h1 = getHistory1h(pair, now);
        double[] lp = getLastTradeInfo(pair);
        rv.price = lp[0];
        Eval ev;
        if (v3CandidateDir(pair, now) != dir) { ev = new Eval(); fail(ev, "v3_noCandidate", "V3 candidate expired / changed side"); }
        else if (s == null) { ev = new Eval(); fail(ev, "noData", "no fresh 5M data"); }
        else ev = v3Evaluate(s, h1, rv.price, (long) lp[1], System.currentTimeMillis(), dir);
        String want = isLong ? "BUY" : "SELL";
        rv.reason = ev.signal.equals(want) ? null : "pre-order revalidation: now " + ev.signal + " - " + ev.reason;
        if (rv.reason == null) {
            String m = marketSafetyReason(pair, isLong);
            if (m != null) rv.reason = "pre-order market check: " + m;
        }
        System.out.println("  [REVALIDATE-V3] " + pair + " " + want + " price=" + rv.price + " | -> "
                + (rv.reason == null ? "PASS (order allowed)" : "FAIL (no order): " + rv.reason));
        if (rv.reason != null) logEval(pair, ev);
        return rv;
    }

    // =========================================================================
    // Main loop - one cycle per minute
    // =========================================================================
    // =========================================================================
    // Main loop — one cycle per minute
    // =========================================================================
    public static void main(String[] args) {
        if (args.length > 0 && "--selftest".equals(args[0])) {
            System.exit(selfTest() ? 0 : 1);
            return;
        }
        System.out.println("=== Bot starting | MODE=" + (LIVE_TRADING_ENABLED ? "LIVE" : "PAPER (live trading disabled)")
                + (BLOCK_ENABLED ? " | ENTRY=BLOCK SCORE (MOMO line below NOT used)" : SWING_ENABLED ? " | ENTRY=SWING (MOMO line below NOT used)" : "") + " | MOMO ENTRY: rolling change 15M>=" + MOMO_CHANGE_15M + "% OR 1H>=" + MOMO_CHANGE_1H + "% OR 4H>=" + MOMO_CHANGE_4H + "% OR 24H>=" + MOMO_CHANGE_24H
                + "% minimum, top " + MOMO_TOP_N + " gainers / losers per timeframe -> 15M EMA" + MOMO_EMA_FAST + "/" + MOMO_EMA_SLOW + " cross in that direction (last " + MOMO_CROSS_LOOKBACK
                + " closed 15M candles) | 1H MACD filter=" + MOMO_MACD_1H_FILTER_ENABLED + " | 15M ADX<" + MOMO_ADX_15M_MAX + " filter=" + MOMO_ADX_15M_FILTER_ENABLED + " | market mood filter=" + (MOOD_FILTER_ENABLED ? "ON (" + MOOD_BREADTH_PERCENT + "% breadth on 4H+24H + BTC 24H, BTC 4H guard " + MOOD_BTC_4H_BLOCK_PERCENT + "%)" : "OFF") + " | LONG=" + MOMO_ENABLE_LONG + " SHORT=" + MOMO_ENABLE_SHORT
                + " | SL=" + FIXED_SL_PERCENT + "% TP=" + FIXED_TP_PERCENT + "% | leverage=" + LEVERAGE + "x | liquid list=" + USE_LIQUID_LIST
                + " (" + COINS_TO_TRADE.length + " symbols) ===");
        if (BLOCK_ENABLED) System.out.println("=== ENTRY LOGIC = BLOCK SCORE: 4H EMA50/200 + Supertrend direction | blocks ON: "
                + (BLK_B1_ON ? "B1 " : "") + (BLK_B2_ON ? "B2 " : "") + (BLK_B3_ON ? "B3 " : "") + (BLK_B4_ON ? "B4 " : "") + (BLK_B5_ON ? "B5 " : "") + (BLK_B6_ON ? "B6 " : "") + (BLK_B7_ON ? "B7 " : "") + (BLK_B8_ON ? "B8 " : "") + (BLK_B9_ON ? "B9 " : "")
                + "| min score " + BLK_MIN_SCORE + " | 15M close + " + (BLK_ENTRY_WINDOW_MS / 60_000L) + " min window | exit SL " + FIXED_SL_PERCENT + "% / TP " + FIXED_TP_PERCENT + "% ===");
        System.out.println("=== Position limit: " + (POSITION_LIMIT_ENABLED ? "ON (total " + MAX_TOTAL_POSITIONS + " | LONG max " + MAX_LONG_POSITIONS + " | SHORT max " + MAX_SHORT_POSITIONS + ")" : "OFF (only MAX_OPEN_POSITIONS " + MAX_OPEN_POSITIONS + ")") + " ===");
        if (POSITION_LIMIT_ENABLED && MAX_LONG_POSITIONS + MAX_SHORT_POSITIONS < MAX_TOTAL_POSITIONS)
            System.err.println("WARNING: MAX_LONG_POSITIONS + MAX_SHORT_POSITIONS is below MAX_TOTAL_POSITIONS - the total can never be reached");
        if (SWING_ENABLED && !BLOCK_ENABLED) System.out.println("=== ENTRY LOGIC = SWING PULLBACK: 4H EMA50/200 + Supertrend bias | 1H EMA9/21 + Supertrend + ADX>" + SWING_ADX_MIN + " | 1H pullback to EMA21 + EMA9 reclaim | exit SL " + FIXED_SL_PERCENT + "% / TP " + FIXED_TP_PERCENT + "% fixed ===");
        if (MOMO_V3_ENABLED) System.out.println("=== ENTRY LOGIC = MOMO V3: 1H top " + V3_TOP_N + " movers (>= " + V3_MIN_1H_CHANGE + "%, valid " + (V3_CANDIDATE_VALID_MS / HOUR_MS)
                + "h) -> 4H EMA50/200 (sep > " + V3_4H_NEUTRAL_PCT + "%) -> 1H EMA20/50 -> 15M pullback to EMA" + (V3_DEEP_PULLBACK ? "20" : "10") + " + reclaim (body >= " + V3_MIN_BODY_PCT
                + "%, ext <= " + V3_MAX_EXT_ATR + " ATR, range <= " + V3_MAX_RANGE_ATR + " ATR) -> max entry deviation " + V3_MAX_ENTRY_DEV_PCT + "% | the MOMO v2 line above is NOT used ===");
        System.out.println("=== Break-even + profit lock: " + (BREAKEVEN_ENABLED
                ? "ENABLED (trigger " + BREAKEVEN_TRIGGER_PERCENT + "%, SL locked at entry +/- " + PROFIT_LOCK_PERCENT + "%)"
                : "DISABLED") + (LIVE_TRADING_ENABLED ? "" : " — not applied in PAPER mode") + " ===");
        if (BREAKEVEN_ENABLED && BREAKEVEN_TRIGGER_PERCENT <= PROFIT_LOCK_PERCENT)
            System.err.println("WARNING: BREAKEVEN_TRIGGER_PERCENT should be greater than PROFIT_LOCK_PERCENT, otherwise the lock level can never be placed");
        System.out.println("=== Trailing SL/TP: " + (TRAILING_ENABLED
                ? "ENABLED (activation " + TRAIL_ACTIVATION_PERCENT + "%, step " + TRAIL_STEP_PERCENT + "%, check every " + (TRAIL_CHECK_INTERVAL_MS / 1000) + "s)"
                : "DISABLED (fixed SL/TP only)") + (LIVE_TRADING_ENABLED ? "" : " — not applied in PAPER mode") + " ===");
        System.out.println("=== Portfolio V2: target " + (PORTFOLIO_PROFIT_TARGET_ENABLED ? PORTFOLIO_PROFIT_TARGET_PERCENT + "%" : "OFF")
                + " of LOCKED MARGIN | breakeven " + (PORTFOLIO_BREAKEVEN_ENABLED ? "ON" : "OFF")
                + " | trailing " + (PORTFOLIO_TRAILING_ENABLED ? "ON" : "OFF") + " | max-loss " + (PORTFOLIO_MAX_LOSS_ENABLED ? PORTFOLIO_MAX_LOSS_PERCENT + "%" : "OFF")
                + " | check every " + (PORTFOLIO_CHECK_INTERVAL_MS / 1000) + "s | re-entry pause " + (PORTFOLIO_REENTRY_PAUSE_MS / 1000) + "s"
                + (LIVE_TRADING_ENABLED ? "" : " | PAPER: simulated positions, state not persisted") + " ===");
        validatePortfolioConfig();
        if (LIVE_TRADING_ENABLED && (API_KEY == null || API_SECRET == null)) {
            System.err.println("FATAL: LIVE_TRADING_ENABLED but DELTA_API_KEY / DELTA_API_SECRET are not set");
            return;
        }
        initInstrumentCache();
        if (LIVE_TRADING_ENABLED) { loadTradeState(); loadPortfolioState(); }

        while (true) {
            try {
                runCycle();
            } catch (Throwable t) {
                System.err.println("[MAIN-LOOP] Uncaught error, continuing: " + t.getMessage());
                t.printStackTrace();
            }
            try {
                long now = System.currentTimeMillis();
                long next = (now / SCAN_STEP_MS + 1) * SCAN_STEP_MS + SCAN_DELAY_MS;
                TimeUnit.MILLISECONDS.sleep(Math.max(1000L, next - now));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static void runEntryScan(Set<String> active) {
        Map<String, Integer> rej = new TreeMap<>();
        int stage2 = 0, signals = 0;

        for (String pair : COINS_TO_TRADE) {
            try {
                // The scan of hundreds of symbols can take longer than the trailing interval, so trailing is also
                // checked from inside the scan loop (same thread -> no concurrent order/TP-SL calls).
                if (LIVE_TRADING_ENABLED && System.currentTimeMillis() - lastTrailPassMs >= TRAIL_CHECK_INTERVAL_MS) runTrailingPass();

                // Portfolio checks also run from inside the scan loop (rate limited), so they never wait for a full scan.
                if (PARAMS.anyEnabled()) runPortfolioProfitCheck();
                String gate = portfolioBlockReason(active.size() + paperTrades.size());
                if (gate != null) {
                    System.out.println("  [PORTFOLIO] entries blocked — scan stopped: " + gate);
                    break;
                }

                if (active.size() + paperTrades.size() >= MAX_OPEN_POSITIONS) break;
                if (POSITION_LIMIT_ENABLED && active.size() + paperTrades.size() >= MAX_TOTAL_POSITIONS) break;
                if (active.contains(pair) || paperTrades.containsKey(pair)) continue;   // no duplicate / conflicting position per symbol
                if (System.currentTimeMillis() - lastTradeTime.getOrDefault(pair, 0L) < COOLDOWN_MS) continue;

                if (BLOCK_ENABLED) {
                    long nw = System.currentTimeMillis();
                    long c15 = BLK_V2_ENABLED ? alignedStart(nw, FIVE_MIN_MS, 0L) : alignedStart(nw, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS);
                    if (nw - c15 > (BLK_V2_ENABLED ? BLK2_ENTRY_WINDOW_MS : BLK_ENTRY_WINDOW_MS)) { reject(rej, "blk_window"); continue; }
                    Long done = BLK_DONE.get(pair);
                    if (done != null && done == c15) { reject(rej, "blk_doneThisCandle"); continue; }      // already rejected on this 15M candle
                    if (BLK_FAST_PREFILTER) {
                        String pf = blkPrefilter(pair, getHistory1h(pair, nw), nw);
                        if (pf != null) { reject(rej, pf); BLK_DONE.put(pair, c15); continue; }
                    }
                }
                // SWING: entries only in the first SWING_ENTRY_WINDOW_MS after a 1H close -> no data requests outside the window
                if (SWING_ENABLED && !BLOCK_ENABLED) {
                    long nw = System.currentTimeMillis();
                    if (nw - alignedStart(nw, HOUR_MS, HTF_ALIGN_OFFSET_MS) > SWING_ENTRY_WINDOW_MS) { reject(rej, "sw_window"); continue; }
                }
                // ---- data: hourly-cached history + ONE small 5M request ----
                Series5 s = getSeries(pair, System.currentTimeMillis());
                if (s == null) { reject(rej, "noData"); continue; }
                momoRecord(pair, s, System.currentTimeMillis());                       // scanner: top movers + market mood (V3: trade-log snapshot only)

                if (BLOCK_ENABLED) {
                    long nowB = System.currentTimeMillis();
                    v3Record(pair, s, nowB);                                           // 1H change for the B5 top-mover ranking
                    Series5 h1 = getHistory1h(pair, nowB);
                    Eval quick = blkEvaluate(pair, s, h1, s.c[s.n - 1], -1, nowB);
                    if (quick.signal.equals("NO TRADE")) {
                        reject(rej, quick.code);
                        if (quick.code.startsWith("blk_score") || quick.code.startsWith("blk_4hBias") || quick.code.startsWith("blk_required") || quick.code.startsWith("blk2_"))
                            BLK_DONE.put(pair, BLK_V2_ENABLED ? alignedStart(nowB, FIVE_MIN_MS, 0L) : alignedStart(nowB, FIFTEEN_MIN_MS, HTF_ALIGN_OFFSET_MS));
                        continue;
                    }
                    if (positionLimitReason(quick.dir > 0) != null) { reject(rej, quick.dir > 0 ? "limit_long" : "limit_short"); continue; }
                    stage2++;
                    double[] lpb = getLastTradeInfo(pair);
                    Eval ev = blkEvaluate(pair, s, h1, lpb[0], (long) lpb[1], System.currentTimeMillis());
                    if (ev.signal.equals("NO TRADE")) { reject(rej, "live_" + ev.code); if (LOG_NO_TRADE_DETAIL) logEval(pair, ev); continue; }
                    boolean isLongB = ev.dir > 0;
                    String sigKeyB = pair + "|" + (isLongB ? "LONG" : "SHORT");
                    if (isSignalRegistered(lastSignalCandle, sigKeyB, ev.candleOpen)) { reject(rej, "duplicateSignal"); continue; }
                    String attKeyB = sigKeyB + "|" + ev.candleOpen;
                    if (signalAttempts.size() > 5000) signalAttempts.clear();
                    if (signalAttempts.getOrDefault(attKeyB, 0) >= MAX_SIGNAL_ATTEMPTS_PER_1H) { reject(rej, "maxAttempts"); continue; }
                    signals++;
                    logEval(pair, ev);
                    signalAttempts.merge(attKeyB, 1, Integer::sum);
                    if (handleSignal(pair, isLongB, ev.v3.replace("\"", "'"), active)) { registerSignal(lastSignalCandle, sigKeyB, ev.candleOpen); invalidatePositionsCache(); }
                    continue;
                }

                if (SWING_ENABLED) {
                    long nowS = System.currentTimeMillis();
                    if (nowS - alignedStart(nowS, HOUR_MS, HTF_ALIGN_OFFSET_MS) > SWING_ENTRY_WINDOW_MS) { reject(rej, "sw_window"); continue; }
                    Series5 h1 = getHistory1h(pair, nowS);
                    Eval quick = swingEvaluate(s, h1, s.c[s.n - 1], -1, nowS);
                    if (quick.signal.equals("NO TRADE")) { reject(rej, quick.code); continue; }
                    stage2++;
                    double[] lps = getLastTradeInfo(pair);
                    Eval ev = swingEvaluate(s, h1, lps[0], (long) lps[1], System.currentTimeMillis());
                    if (ev.signal.equals("NO TRADE")) { reject(rej, "live_" + ev.code); if (LOG_NO_TRADE_DETAIL) logEval(pair, ev); continue; }
                    boolean isLongS = ev.dir > 0;
                    String sigKeyS = pair + "|" + (isLongS ? "LONG" : "SHORT");
                    if (isSignalRegistered(lastSignalCandle, sigKeyS, ev.candleOpen)) { reject(rej, "duplicateSignal"); continue; }
                    String attKeyS = sigKeyS + "|" + ev.candleOpen;
                    if (signalAttempts.size() > 5000) signalAttempts.clear();
                    if (signalAttempts.getOrDefault(attKeyS, 0) >= MAX_SIGNAL_ATTEMPTS_PER_1H) { reject(rej, "maxAttempts"); continue; }
                    signals++;
                    logEval(pair, ev);
                    signalAttempts.merge(attKeyS, 1, Integer::sum);
                    if (handleSignal(pair, isLongS, ev.v3.replace("\"", "'"), active)) registerSignal(lastSignalCandle, sigKeyS, ev.candleOpen);
                    continue;
                }

                if (MOMO_V3_ENABLED) {
                    long nowV = System.currentTimeMillis();
                    v3Record(pair, s, nowV);                                           // completed 1H change for the V3 ranking
                    v3UpdateCandidate(pair, nowV, COINS_TO_TRADE.length);
                    int dir = v3CandidateDir(pair, nowV);
                    if (dir == 0) { reject(rej, "v3_noCandidate"); continue; }
                    Series5 h1 = getHistory1h(pair, nowV);                             // only candidates need the long 1H history
                    Eval quick = v3Evaluate(s, h1, s.c[s.n - 1], -1, nowV, dir);
                    if (quick.signal.equals("NO TRADE")) { reject(rej, quick.code); continue; }
                    stage2++;
                    double[] lpv = getLastTradeInfo(pair);
                    Eval ev = v3Evaluate(s, h1, lpv[0], (long) lpv[1], System.currentTimeMillis(), dir);
                    if (ev.signal.equals("NO TRADE")) { reject(rej, "live_" + ev.code); if (LOG_NO_TRADE_DETAIL) logEval(pair, ev); continue; }
                    boolean isLongV = dir > 0;
                    String sigKeyV = pair + "|" + (isLongV ? "LONG" : "SHORT");
                    if (isSignalRegistered(lastSignalCandle, sigKeyV, ev.candleOpen)) { reject(rej, "duplicateSignal"); continue; }   // one entry per reclaim candle
                    String attKeyV = sigKeyV + "|" + ev.candleOpen;
                    if (signalAttempts.size() > 5000) signalAttempts.clear();
                    if (signalAttempts.getOrDefault(attKeyV, 0) >= MAX_SIGNAL_ATTEMPTS_PER_1H) { reject(rej, "maxAttempts"); continue; }
                    signals++;
                    logEval(pair, ev);
                    signalAttempts.merge(attKeyV, 1, Integer::sum);
                    if (handleSignal(pair, isLongV, ctxOfV3(ev, pair), active)) registerSignal(lastSignalCandle, sigKeyV, ev.candleOpen);
                    continue;
                }

                // ---- STAGE 1: momentum (15M / 1H / 4H / 24H, OR) + 15M EMA10/20 cross in that direction ----
                long now0 = System.currentTimeMillis();
                Eval quick = evaluateStage1(s, s.c[s.n - 1], now0);
                if (quick.dir == 0) { reject(rej, quick.code); continue; }

                // ---- STAGE 2: safety checks with the real live price ----
                stage2++;
                double[] lp = getLastTradeInfo(pair);
                long now1 = System.currentTimeMillis();
                Eval ev = evaluateFull(s, lp[0], (long) lp[1], now1);
                if (ev.signal.equals("NO TRADE")) {
                    reject(rej, "live_" + ev.code);
                    if (LOG_NO_TRADE_DETAIL) logEval(pair, ev);
                    continue;
                }

                boolean isLong = ev.signal.equals("BUY");
                String rp = momoRankProblem(pair, isLong ? 1 : -1, System.currentTimeMillis(), COINS_TO_TRADE.length);
                if (rp != null) { reject(rej, "notTopMover"); if (LOG_NO_TRADE_DETAIL) System.out.println("  [MOMO] " + pair + " - " + rp); continue; }
                String mp = moodProblem(isLong ? 1 : -1, System.currentTimeMillis(), COINS_TO_TRADE.length);
                if (mp != null) { reject(rej, "marketMood"); if (LOG_NO_TRADE_DETAIL) System.out.println("  [MOOD] " + pair + " - " + mp); continue; }
                String sigKey = pair + "|" + (isLong ? "LONG" : "SHORT");
                // ONE entry per symbol + direction per EMA cross (ev.candleOpen = start of the 15M cross candle)
                if (isSignalRegistered(lastSignalCandle, sigKey, ev.candleOpen)) { reject(rej, "duplicateSignal"); continue; }
                String attKey = sigKey + "|" + ev.candleOpen;
                if (signalAttempts.size() > 5000) signalAttempts.clear();
                if (signalAttempts.getOrDefault(attKey, 0) >= MAX_SIGNAL_ATTEMPTS_PER_1H) { reject(rej, "maxAttempts"); continue; }
                signals++;
                logEval(pair, ev);
                signalAttempts.merge(attKey, 1, Integer::sum);
                if (handleSignal(pair, isLong, ctxOf(ev), active)) registerSignal(lastSignalCandle, sigKey, ev.candleOpen);   // marked only after a real entry
            } catch (Exception ex) {
                System.err.println("Error on " + pair + ": " + ex.getMessage());
            }
        }
        String[] moodDesc = new String[1];
        marketMood(System.currentTimeMillis(), COINS_TO_TRADE.length, moodDesc);
        System.out.println("=== Market mood: " + moodDesc[0] + (MOMO_V3_ENABLED ? " (V3: not used for entries)" : MOOD_FILTER_ENABLED ? "" : " (filter OFF)") + " ===");
        if (MOMO_V3_ENABLED) System.out.println("=== V3 active candidates: " + V3_CAND.size() + " | 1H changes recorded: " + V3_SCAN.size() + " ===");
        System.out.println("=== Scan complete | mode=" + (LIVE_TRADING_ENABLED ? "LIVE" : "PAPER") + " stage2=" + stage2
                + " signals=" + signals + " | rejections=" + rej + (candleFailures.isEmpty() ? "" : " | candle request failures=" + candleFailures) + " ===");
        candleFailures.clear();
    }


    // =========================================================================
    // OFFLINE SELF-TESTS (no network, no API keys):  --selftest
    // =========================================================================
    private static int testsRun = 0, testsFailed = 0;

    // synthetic market: steady drift `dir`, the last `moveBars` closed 5M candles move `move` % in total
    static Series5 momoMarket(int dir, double move, int moveBars, long lastStart) {
        int n = 900;
        Series5 s = new Series5(n);
        double p = 100;
        for (int i = 0; i < n; i++) {
            s.t[i] = lastStart - (long) (n - 1 - i) * FIVE_MIN_MS;
            double drift = i >= n - moveBars ? dir * move / moveBars : -dir * 0.01 + 0.25 * Math.sin(i * 0.37);   // choppy history (low ADX), then the move
            double o = p, c = p * (1 + drift / 100.0);
            s.o[i] = o; s.c[i] = c; s.h[i] = Math.max(o, c) * 1.0008; s.l[i] = Math.min(o, c) * 0.9992; s.v[i] = 1_000_000;
            p = c;
        }
        return s;
    }


    // ---- V3 synthetic data: hourly trend (for 4H / 1H) and a 5M series whose last completed 15M candle is a pullback-reclaim ----
    static Series5 v3Hourly(int dir, long lastClosedStart, int n) {
        Series5 s = new Series5(n + 1);                      // + the forming hour
        double p = 100;
        for (int i = 0; i <= n; i++) {
            s.t[i] = lastClosedStart - (long) (n - 1 - i) * HOUR_MS;
            double o = p, c = p * (1 + dir * 0.0006);
            s.o[i] = o; s.c[i] = c; s.h[i] = Math.max(o, c) * 1.002; s.l[i] = Math.min(o, c) * 0.998; s.v[i] = 1_000_000;
            p = c;
        }
        return s;
    }
    // bodyFrac: share of the reclaim candle range that is body (0.81 = clean candle); closeUp = close above the previous close (%)
    static Series5 v3Five(int dir, long last5Start, double dipPct, double closeUpPct) {
        int n = 600;
        Series5 s = new Series5(n);
        double p = 100;
        for (int i = 0; i < n - 3; i++) {
            s.t[i] = last5Start - (long) (n - 1 - i) * FIVE_MIN_MS;
            double o = p, c = p * (1 + dir * 0.0001);
            s.o[i] = o; s.c[i] = c; s.h[i] = Math.max(o, c) * 1.0015; s.l[i] = Math.min(o, c) * 0.9985; s.v[i] = 1_000_000;
            p = c;
        }
        // last three 5M candles = the signal 15M candle: open dips against the trend, then closes beyond the previous close
        double prev = p, open = prev * (1 - dir * (dipPct - 0.05) / 100.0), ext = prev * (1 - dir * dipPct / 100.0), close = prev * (1 + dir * closeUpPct / 100.0);
        double[] cs = {prev * (1 - dir * (dipPct - 0.10) / 100.0), prev, close};
        double po = open;
        for (int k = 0; k < 3; k++) {
            int i = n - 3 + k;
            s.t[i] = last5Start - (long) (2 - k) * FIVE_MIN_MS;
            s.o[i] = po; s.c[i] = cs[k];
            double hi = Math.max(po, cs[k]), lo = Math.min(po, cs[k]);
            if (k == 0) { if (dir > 0) lo = Math.min(lo, ext); else hi = Math.max(hi, ext); }
            if (k == 2) { if (dir > 0) hi = close * 1.0002; else lo = close * 0.9998; }
            s.h[i] = hi; s.l[i] = lo; s.v[i] = 1_000_000;
            po = cs[k];
        }
        return s;
    }

    static boolean selfTest() {
        testsRun = 0; testsFailed = 0;
        selfTestMode = true;
        File tmpDir = new File(System.getProperty("java.io.tmpdir"), "dcx-selftest-" + System.nanoTime());
        tmpDir.mkdirs();
        tradeStateFile = new File(tmpDir, "trade_state_test.json").getPath();
        portfolioStateFile = new File(tmpDir, "portfolio_state_test.json").getPath();

        System.out.println("[Test] Fixed SL / TP, break-even, trailing");
        SlTp l = computeFixedSlTp(true, 100.0, 0.0001), sh = computeFixedSlTp(false, 100.0, 0.0001);
        check("LONG fixed SL / TP from the entry", l.ok && Math.abs(l.sl - 100 * (1 - FIXED_SL_PERCENT / 100)) < 1e-6 && Math.abs(l.tp - 100 * (1 + FIXED_TP_PERCENT / 100)) < 1e-6);
        check("SHORT fixed SL / TP from the entry", sh.ok && Math.abs(sh.sl - 100 * (1 + FIXED_SL_PERCENT / 100)) < 1e-6 && Math.abs(sh.tp - 100 * (1 - FIXED_TP_PERCENT / 100)) < 1e-6);
        BeStep be0 = computeBreakeven(true, 100, l.sl, 100 * (1 + BREAKEVEN_TRIGGER_PERCENT / 200), 0.0001);
        BeStep be1 = computeBreakeven(true, 100, l.sl, 100 * (1 + BREAKEVEN_TRIGGER_PERCENT / 100) + 0.01, 0.0001);
        check("break-even: no move before the trigger", !be0.move);
        check("break-even: SL moves to entry + lock after the trigger", be1.move && Math.abs(be1.newSl - 100 * (1 + PROFIT_LOCK_PERCENT / 100)) < 1e-6);
        TrailStep tr0 = computeTrail(true, 100, l.sl, l.tp, 100 * (1 + TRAIL_ACTIVATION_PERCENT / 200), false, 0, 0.0001);
        TrailStep tr1 = computeTrail(true, 100, l.sl, l.tp, 100 * (1 + (TRAIL_ACTIVATION_PERCENT + 2 * TRAIL_STEP_PERCENT) / 100), false, 0, 0.0001);
        check("trailing: inactive below the activation", !tr0.active);
        check("trailing: active and SL / TP moved together after activation + steps", tr1.active && tr1.move && tr1.newSl > l.sl && Math.abs((tr1.newTp - tr1.newSl) - (l.tp - l.sl)) < 1e-6);

        System.out.println("[Test] Momentum direction (OR over 15M / 1H / 4H / 24H)");
        check("only 24H beyond its threshold -> LONG", momoDirection(new double[]{0.2, 0.5, 1.0, MOMO_CHANGE_24H + 1}) == 1);
        check("only 15M beyond its threshold -> SHORT", momoDirection(new double[]{-MOMO_CHANGE_15M - 0.1, -0.5, 0.0, 0.0}) == -1);
        check("1H +2.1% -> LONG", momoDirection(new double[]{0.0, 2.1, 0.0, 0.0}) == 1);
        check("1H -5.19% -> SHORT", momoDirection(new double[]{0.0, -5.19, 0.0, 0.0}) == -1);
        check("1H -3% and 24H +8% -> conflict, no trade", momoDirection(new double[]{0.0, -3.0, 0.0, 8.0}) == 2);
        check("nothing beyond its threshold -> no trade", momoDirection(new double[]{MOMO_CHANGE_15M - 0.1, MOMO_CHANGE_1H - 0.1, MOMO_CHANGE_4H - 0.1, MOMO_CHANGE_24H - 0.1}) == 0);
        check("missing data is ignored", momoDirection(new double[]{Double.NaN, 2.5, Double.NaN, Double.NaN}) == 1);

        System.out.println("[Test] Rolling change");
        long last = alignedStart(1_800_000_000_000L, FIVE_MIN_MS, 0L);
        long now = last + FIVE_MIN_MS + 30_000L;
        Series5 up = momoMarket(1, 3.0, 12, last);
        double ch1h = rollingChange(up, up.c[up.n - 1], now, HOUR_MS);
        check("1H rolling change measured (~+3%)", ch1h > 2.5 && ch1h < 3.5);
        check("not enough history -> NaN", Double.isNaN(rollingChange(momoMarket(1, 3, 12, last), 100, now, 10_000L * HOUR_MS)));

        System.out.println("[Test] Decision (momentum + 15M EMA10/20 cross)");
        Series5 flat = momoMarket(1, 0.3, 12, last);
        for (int i = 0; i < flat.n; i++) { flat.o[i] = flat.c[i] = 100; flat.h[i] = 100.05; flat.l[i] = 99.95; }   // no move on any timeframe
        Eval ef = evaluateStage1(flat, flat.c[flat.n - 1], now);
        check("no momentum -> NO TRADE", ef.dir == 0 && ef.code.equals("momo_noMomentum"));
        Series5 dn = momoMarket(-1, 3.0, 12, last);
        Eval eu = evaluateStage1(up, up.c[up.n - 1], now), ed = evaluateStage1(dn, dn.c[dn.n - 1], now);
        check("up-move after a down drift: EMA10 crosses up -> LONG", eu.dir == 1);
        check("down-move after an up drift: EMA10 crosses down -> SHORT", ed.dir == -1);
        Eval fu = evaluateFull(up, up.c[up.n - 1], 1000L, now);
        check("live checks pass -> BUY signal", "BUY".equals(fu.signal));
        check("signal id = start of the 15M cross candle", fu.candleOpen > 0 && fu.candleOpen % FIFTEEN_MIN_MS == 0);
        check("1H MACD + 15M ADX computed and recorded on the signal", fu.macd1h > MOMO_MACD_1H_MIN_PCT && fu.adx15 < MOMO_ADX_15M_MAX);
        Series5 trend = momoMarket(1, 3.0, 12, last);
        for (int i = 1; i < trend.n; i++) { double c = trend.c[i - 1] * 1.002; trend.o[i] = trend.c[i - 1]; trend.c[i] = c; trend.h[i] = c * 1.0005; trend.l[i] = trend.o[i] * 0.9995; }
        check("steady one-way trend -> high 15M ADX", adx15m(trend, now) > MOMO_ADX_15M_MAX);
        check("1H MACD sign follows the direction", macdHist1h(trend, now, 1) > 0 && macdHist1h(trend, now, -1) < 0);
        check("not enough history -> MACD / ADX NaN", Double.isNaN(macdHist1h(trimSeries(up, 100), now, 1)) && Double.isNaN(adx15m(trimSeries(up, 100), now)));
        if (MOMO_ADX_15M_FILTER_ENABLED) {
            Eval et = evaluateStage1(trend, trend.c[trend.n - 1], now);
            check("ADX filter rejects an exhausted trend (or no fresh cross)", et.dir == 0);
        }
        check("stale price -> no entry", !"BUY".equals(evaluateFull(up, up.c[up.n - 1], ENTRY_MAX_PRICE_AGE_MS + 1000L, now).signal));

        System.out.println("[Test] Top movers (top N per timeframe, OR)");
        MOMO_SCAN.clear();
        long t = System.currentTimeMillis();
        for (int i = 0; i < 30; i++) MOMO_SCAN.put("G" + i, new double[]{0, 2.0 + i, 0, 0, t});
        for (int i = 0; i < 30; i++) MOMO_SCAN.put("L" + i, new double[]{0, -2.0 - i, 0, 0, t});
        MOMO_SCAN.put("D", new double[]{0, 0.5, 0, 40.0, t});
        check("top 1H gainer passes", momoRankProblem("G29", 1, t, 61) == null);
        check("rank " + (MOMO_TOP_N + 1) + " is outside, rank " + MOMO_TOP_N + " inside", momoRankProblem("G" + (29 - MOMO_TOP_N), 1, t, 61) != null && momoRankProblem("G" + (30 - MOMO_TOP_N), 1, t, 61) == null);
        check("top 1H loser passes for SHORT", momoRankProblem("L29", -1, t, 61) == null);
        check("a gainer is never a SHORT candidate", momoRankProblem("G29", -1, t, 61) != null);
        check("24H top gainer alone (OR) qualifies", momoRankProblem("D", 1, t, 61) == null);
        check("scanner warm-up blocks the ranking", momoRankProblem("G29", 1, t, 1000) != null);

        System.out.println("[Test] Market mood");
        MOMO_SCAN.clear();
        for (int i = 0; i < 80; i++) MOMO_SCAN.put("D" + i, new double[]{0, 0, -1, -3, t});
        for (int i = 0; i < 20; i++) MOMO_SCAN.put("U" + i, new double[]{0, 0, 1, 3, t});
        MOMO_SCAN.put(MOOD_BTC_PAIR, new double[]{0, 0, -0.5, -2, t});
        check("80% down + BTC down -> SHORT mood", marketMood(t, 101, null) == -1);
        check("SHORT mood blocks LONG, allows SHORT", moodProblem(1, t, 101) != null && moodProblem(-1, t, 101) == null);
        MOMO_SCAN.put(MOOD_BTC_PAIR, new double[]{0, 0, -0.5, 2, t});
        check("breadth down but BTC up -> NEUTRAL (both allowed)", marketMood(t, 101, null) == 0 && moodProblem(1, t, 101) == null);
        MOMO_SCAN.clear();
        for (int i = 0; i < 70; i++) MOMO_SCAN.put("U" + i, new double[]{0, 0, 1, 3, t});
        for (int i = 0; i < 30; i++) MOMO_SCAN.put("D" + i, new double[]{0, 0, -1, -3, t});
        MOMO_SCAN.put(MOOD_BTC_PAIR, new double[]{0, 0, 0.5, 2, t});
        check("70% up + BTC up -> LONG mood, SHORT blocked", marketMood(t, 101, null) == 1 && moodProblem(-1, t, 101) != null);
        MOMO_SCAN.clear();
        for (int i = 0; i < 50; i++) MOMO_SCAN.put("U" + i, new double[]{0, 0, 1, 3, t});
        for (int i = 0; i < 50; i++) MOMO_SCAN.put("D" + i, new double[]{0, 0, -1, -3, t});
        MOMO_SCAN.put(MOOD_BTC_PAIR, new double[]{0, 0, -(MOOD_BTC_4H_BLOCK_PERCENT + 0.5), 1, t});
        boolean g = MOOD_BTC_4H_BLOCK_PERCENT > 0;
        check("BTC 4H falling hard -> LONG blocked only if the guard is on", (moodProblem(1, t, 101) != null) == g && moodProblem(-1, t, 101) == null);
        MOMO_SCAN.put(MOOD_BTC_PAIR, new double[]{0, 0, MOOD_BTC_4H_BLOCK_PERCENT + 0.5, 1, t});
        check("BTC 4H rising hard -> SHORT blocked only if the guard is on", (moodProblem(-1, t, 101) != null) == g && moodProblem(1, t, 101) == null);
        MOMO_SCAN.put(MOOD_BTC_PAIR, new double[]{0, 0, -(MOOD_BTC_4H_BLOCK_PERCENT - 0.5), 1, t});
        check("BTC 4H small move -> both allowed", moodProblem(1, t, 101) == null && moodProblem(-1, t, 101) == null);
        MOMO_SCAN.put("U0", new double[]{0.5, 1.5, 2.5, 3.5, t});
        String snapL = entrySnapshot("U0", true), snapS = entrySnapshot("U0", false);
        check("trade-log snapshot has every column", snapL.split(",", -1).length == ENTRY_HEADER.split(",").length && snapL.startsWith("0.50,1.50,2.50,3.50,"));
        check("snapshot BTC change signed by the trade direction", snapL.split(",", -1)[10].equals(fmt2(-(MOOD_BTC_4H_BLOCK_PERCENT - 0.5))) && snapS.split(",", -1)[10].equals(fmt2(MOOD_BTC_4H_BLOCK_PERCENT - 0.5)));
        check("snapshot without data keeps the column count", entrySnapshot("NONE", true).split(",", -1).length == ENTRY_HEADER.split(",").length);
        BookInfo bk = new BookInfo(); bk.bid = 99.9; bk.ask = 100.1; bk.bidNotional = 3000; bk.askNotional = 1000;
        String ex = execSnapshot(bk, true, 100.0, 100.2, 2500);
        String[] exs = ex.split(",", -1);
        check("exec snapshot: column count, spread, imbalance, LONG slippage worse = +", exs.length == EXEC_HEADER.split(",").length
                && Math.abs(Double.parseDouble(exs[0]) - 0.2) < 1e-6 && exs[3].equals("0.50") && exs[6].equals("0.2000") && exs[7].equals("2.5"));
        check("exec snapshot: SHORT filled lower = worse = +, no book keeps columns", execSnapshot(null, false, 100.0, 99.8, 0).split(",", -1)[6].equals("0.2000")
                && execSnapshot(null, false, 100.0, 99.8, 0).split(",", -1).length == EXEC_HEADER.split(",").length);
        check("full snapshot header = entry + exec, empty row matches", (ENTRY_EMPTY + "," + commas(EXEC_HEADER.split(",").length - 1)).split(",", -1).length == SNAP_HEADER.split(",").length
                && SNAP_EMPTY.split(",", -1).length == SNAP_HEADER.split(",").length);
        MOMO_SCAN.clear();

        System.out.println("[Test] Order helpers");
        check("filled 40% of 10 = partial", isPartialFill(10, 4));
        check("fully filled is not partial", !isPartialFill(10, 10));
        check("error body detected", isErrorResponse("{\"err_code_dcx\":\"x\"}") && isErrorResponse("") && isErrorResponse(null));
        check("normal body accepted", !isErrorResponse("{\"message\":\"success\"}"));


        System.out.println("[Test] MOMO V3 (candidate, 4H / 1H trend, 15M pullback + reclaim)");
        {
            long cur15 = alignedStart(1_800_000_000_000L, FOUR_HOUR_MS, 0L) + HOUR_MS + 30 * MIN_MS;   // 15M candle start, not a 4H boundary
            long last5 = cur15 - FIVE_MIN_MS;                                                           // last 5M candle of the signal 15M candle
            long nowV = cur15 + 30_000L;
            long last1h = alignedStart(nowV, HOUR_MS, 0L) - HOUR_MS;
            Series5 h1L = v3Hourly(1, last1h, 1000), h1S = v3Hourly(-1, last1h, 1000);
            Series5 fL = v3Five(1, last5, 0.30, 0.05), fS = v3Five(-1, last5, 0.30, 0.05);
            double pxL = fL.c[fL.n - 1], pxS = fS.c[fS.n - 1];
            Eval vl = v3Evaluate(fL, h1L, pxL, 1000L, nowV, 1);
            Eval vs = v3Evaluate(fS, h1S, pxS, 1000L, nowV, -1);
            check("V3 LONG pullback-reclaim in a 4H + 1H uptrend -> BUY (" + vl.code + " " + vl.reason + ")", "BUY".equals(vl.signal));
            check("V3 SHORT mirror -> SELL (" + vs.code + " " + vs.reason + ")", "SELL".equals(vs.signal));
            check("V3 signal id = start of the completed 15M reclaim candle", vl.candleOpen == cur15 - FIFTEEN_MIN_MS);
            check("V3 LONG rejected when the 4H trend is down", "v3_4hTrend".equals(v3Evaluate(fL, h1S, pxL, 1000L, nowV, 1).code));
            check("V3 rejected without 200 completed 4H candles", "v3_4hHistory".equals(v3Evaluate(fL, trimSeries(h1L, 500), pxL, 1000L, nowV, 1).code));
            check("V3 rejected when the live price is > 0.30% worse than the signal close", "v3_deviation".equals(v3Evaluate(fL, h1L, pxL * 1.004, 1000L, nowV, 1).code));
            check("V3 better live price (no chasing) still allowed", "BUY".equals(v3Evaluate(fL, h1L, pxL * 0.999, 1000L, nowV, 1).signal));
            check("V3 no pullback to EMA10 -> rejected", "v3_noPullback".equals(v3Evaluate(v3Five(1, last5, 0.00, 0.25), h1L, pxL, 1000L, nowV, 1).code));
            Series5 bear = v3Five(1, last5, 0.30, 0.05);
            bear.c[bear.n - 1] = bear.o[bear.n - 3] * 0.9999;    // closes below its open -> not bullish
            check("V3 reclaim candle must be bullish for LONG", !"BUY".equals(v3Evaluate(bear, h1L, bear.c[bear.n - 1], 1000L, nowV, 1).signal));
            check("V3 stale price -> rejected", "stalePrice".equals(v3Evaluate(fL, h1L, pxL, ENTRY_MAX_PRICE_AGE_MS + 1000L, nowV, 1).code));
            check("V3 direction 0 -> not a candidate", "v3_noCandidate".equals(v3Evaluate(fL, h1L, pxL, 1000L, nowV, 0).code));

            // candidate ranking / validity
            V3_SCAN.clear(); V3_CAND.clear();
            long hs = alignedStart(nowV, HOUR_MS, 0L) - HOUR_MS;
            for (int i = 0; i < 60; i++) V3_SCAN.put("G" + i, new double[]{1.0 + i * 0.1, hs});
            for (int i = 0; i < 60; i++) V3_SCAN.put("L" + i, new double[]{-1.0 - i * 0.1, hs});
            for (int i = 0; i < 10; i++) V3_SCAN.put("F" + i, new double[]{0.2, hs});
            check("V3 top 1H gainer qualifies LONG", v3Qualify("G59", nowV, 130, null) == 1);
            check("V3 gainer outside the top " + V3_TOP_N + " does not qualify", v3Qualify("G0", nowV, 130, null) == 0 && v3Qualify("G10", nowV, 130, null) == 1);
            check("V3 top 1H loser qualifies SHORT", v3Qualify("L59", nowV, 130, null) == -1);
            check("V3 move below the minimum never qualifies", v3Qualify("F0", nowV, 130, null) == 0);
            check("V3 ranking warm-up blocks qualification", v3Qualify("G59", nowV, 1000, null) == 0);
            v3UpdateCandidate("G59", nowV, 130);
            check("V3 candidate active after qualifying", v3CandidateDir("G59", nowV) == 1);
            check("V3 candidate expires " + (V3_CANDIDATE_VALID_MS / HOUR_MS) + "h after the qualifying 1H candle closed",
                    v3CandidateDir("G59", hs + HOUR_MS + V3_CANDIDATE_VALID_MS - 1) == 1 && v3CandidateDir("G59", hs + HOUR_MS + V3_CANDIDATE_VALID_MS) == 0);
            V3_SCAN.put("G59", new double[]{-9.0, hs}); V3_CAND.put("G59|L", nowV + HOUR_MS);
            v3UpdateCandidate("G59", nowV, 130);
            check("V3 a coin is never LONG and SHORT candidate together", v3CandidateDir("G59", nowV) == -1 && !V3_CAND.containsKey("G59|L"));
            Series5 h5 = v3Five(1, last5, 0.30, 0.05);
            double[] c1h = v3Change1h(h5, nowV);
            check("V3 completed 1H change computed from 5M candles", c1h != null && (long) c1h[1] == hs);
            V3_SCAN.clear(); V3_CAND.clear();
        }
        System.out.println("[Test] LONG / SHORT position limit");
        check("limit: total full blocks both sides", positionLimitCheck(true, MAX_LONG_POSITIONS, MAX_TOTAL_POSITIONS - MAX_LONG_POSITIONS) != null && positionLimitCheck(false, MAX_TOTAL_POSITIONS - MAX_SHORT_POSITIONS, MAX_SHORT_POSITIONS) != null);
        check("limit: LONG side full blocks only LONG", positionLimitCheck(true, MAX_LONG_POSITIONS, 0) != null && (MAX_LONG_POSITIONS >= MAX_TOTAL_POSITIONS || positionLimitCheck(false, MAX_LONG_POSITIONS, 0) == null));
        check("limit: SHORT side full blocks only SHORT", positionLimitCheck(false, 0, MAX_SHORT_POSITIONS) != null && (MAX_SHORT_POSITIONS >= MAX_TOTAL_POSITIONS || positionLimitCheck(true, 0, MAX_SHORT_POSITIONS) == null));
        check("limit: free slots allow entries", positionLimitCheck(true, 0, 0) == null && positionLimitCheck(false, 0, 0) == null);
        System.out.println("\n=== SELF-TEST " + (testsFailed == 0 ? "PASSED" : "FAILED") + ": " + (testsRun - testsFailed) + "/" + testsRun + " ===");
        return testsFailed == 0;
    }


}

