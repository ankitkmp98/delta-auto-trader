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
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// =============================================================================
// MULTI-TIMEFRAME COUNTER-TREND SUPERTREND STRATEGY (fixed SL / TP)
//
//   Supertrend(10, 3.0) is calculated ONLY from CLOSED candles on 1H, 2H, 3H, 4H.
//   Higher-timeframe candles are built from CLOSED 5M candles (time-aligned, complete buckets only).
//
//   LONG  (all must be true)                      SHORT (all must be true)
//   1. 1H,2H,3H,4H Supertrend = RED (closed)      1. 1H,2H,3H,4H Supertrend = GREEN (closed)
//   2. last CLOSED 1H candle  = GREEN             2. last CLOSED 1H candle  = RED
//   3. last CLOSED 2H candle  = GREEN             3. last CLOSED 2H candle  = RED
//   4. DEVELOPING 3H candle   = GREEN             4. DEVELOPING 3H candle   = RED
//   5. DEVELOPING 4H candle   = GREEN             5. DEVELOPING 4H candle   = RED
//   6. 15M EMA9 > EMA21 (closed 15M)              6. 15M EMA9 < EMA21 (closed 15M)
//   7. last CLOSED 5M candle closes ABOVE the     7. last CLOSED 5M candle closes BELOW the
//      previous confirmed swing high                 previous confirmed swing low
//
//   Developing candle colour = current price vs the actual open of that candle (provisional filter only,
//   never used for Supertrend). It is re-checked right before the order is sent.
//
//   SL / TP = fixed % from the ACTUAL average filled entry price. Trailing is not part of this strategy.
//   LIVE_TRADING_ENABLED is false by default -> PAPER mode (signals + simulated SL/TP results only).
//
// Run the offline logic tests with:  java -cp <classes>:<org.json jar> CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE --selftest
// =============================================================================
public class CoinDCXFuturesTrader8C_BUY_SELL_NEW_LOGIC_THREE {

    // =========================================================================
    // Execution mode  (keep false until backtesting + paper trading are successful)
    // =========================================================================
    static final boolean LIVE_TRADING_ENABLED = true;

    // =========================================================================
    // Fixed SL / TP (percent of the actual average entry price)
    // =========================================================================
    static final double  FIXED_SL_PERCENT = 1.0;
    static final double  FIXED_TP_PERCENT = 0.6;
    static final boolean TRAILING_ENABLED = false;   // not implemented in this strategy version (warns if set to true)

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

    private static final int MAX_OPEN_POSITIONS = 5;

    private static final int  POSITION_ID_MAX_RETRIES = 5;
    private static final long POSITION_ID_RETRY_DELAY_MS = 1500L;

    // =========================================================================
    // Capital configuration (unchanged)
    // =========================================================================
    private static final double FIXED_MARGIN = 800.0;   // legacy sizing: notional INR value = FIXED_MARGIN
    private static final int    LEVERAGE     = 5;
    static final double  USDT_INR_RATE       = 102.0;

    // =========================================================================
    // Time constants / candle alignment
    // =========================================================================
    static final long MIN_MS         = 60_000L;
    static final long FIVE_MIN_MS    = 5 * MIN_MS;
    static final long FIFTEEN_MIN_MS = 15 * MIN_MS;
    static final long HOUR_MS        = 60 * MIN_MS;
    // 1H/2H/3H/4H buckets are epoch(UTC)-aligned plus this offset. VERIFY against CoinDCX 3H/4H candles on the
    // exchange chart before trusting the signals (change here if CoinDCX anchors its higher candles differently).
    static final long HTF_ALIGN_OFFSET_MS = 0L;

    // =========================================================================
    // Indicators
    // =========================================================================
    static final int    ST_PERIOD     = 10;
    static final double ST_MULTIPLIER = 3.0;
    static final int    EMA_FAST      = 9;
    static final int    EMA_SLOW      = 21;
    static final int    ATR_PERIOD_FOR_ST = ST_PERIOD;

    // =========================================================================
    // Data fetching
    // =========================================================================
    // Max candles per request is NOT verified for CoinDCX; bigger requests are split into pages.
    static final int  MAX_BARS_PER_CALL = 500;
    static final long MIN_REQUEST_GAP_MS = 60L;

    static final int HTF_ST_BARS        = 50;                       // closed candles per HTF used for Supertrend (more = closer to a chart)
    static final int HTF_MIN_BARS       = 30;                       // minimum closed candles per HTF
    static final int HTF_FETCH_5M_BARS  = HTF_ST_BARS * 48 + 52;    // 4H = 48 x 5M
    static final int HTF_REFRESH_THREADS = 4;
    static final long HTF_REFRESH_DELAY_MS = 20_000L;               // refresh this long after each 1H boundary
    static final int HTF_REFRESH_RETRIES = 3;
    static final long HTF_RETRY_SLEEP_MS = 4_000L;

    static final int ENTRY_FETCH_5M     = 260;                      // 5M candles fetched per shortlisted symbol (>= 4H + 15M EMA warm-up)
    static final int ENTRY_MIN_BARS_5M  = 120;
    static final int EMA15_MIN_BARS     = 40;

    // =========================================================================
    // 5M breakout
    // =========================================================================
    static final int SWING_PIVOT_BARS   = 3;    // a swing high/low needs this many lower highs / higher lows on each side
    static final int SWING_LOOKBACK_5M  = 60;   // how far back the previous confirmed swing may be

    // =========================================================================
    // Timing / duplicate protection
    // =========================================================================
    static final long ENTRY_MAX_AGE_MS = 90_000L;           // the closed 5M signal candle must be <= 90s old
    static final long COOLDOWN_MS      = 15L * 60 * 1000L;
    static final long SCAN_STEP_MS     = 60_000L;
    static final long SCAN_DELAY_MS    = 5_000L;
    static final long PAPER_MAX_HOLD_MS = 24L * 60 * 60 * 1000L;

    static final boolean LOG_TRADES_CSV = true;
    static final String  TRADE_LOG_FILE = "trade_log_v4.csv";
    static final String  PAPER_LOG_FILE = "paper_trade_log_v4.csv";

    private static final double LIMIT_ORDER_BUFFER_PCT = 0.0005;

    static class TradeInfo {
        boolean isLong;
        double entry, sl, tp;
        double initialSl, risk;
        double maxPrice, minPrice;
        long openedMs;
        String ctx = "";
    }
    static class PaperTrade {
        boolean isLong;
        double entry, sl, tp;
        long openedMs;
        String ctx = "";
    }
    private static final Map<String, TradeInfo> tradeState = new ConcurrentHashMap<>();
    private static final Map<String, PaperTrade> paperTrades = new ConcurrentHashMap<>();
    private static final Map<String, JSONObject> instrumentCache = new ConcurrentHashMap<>();
    private static long lastCacheUpdate = 0;
    private static final Map<String, Long> lastTradeTime = new ConcurrentHashMap<>();
    private static final Map<String, Long> lastSignalCandle = new ConcurrentHashMap<>();
    private static final Map<String, HtfState> htfCache = new ConcurrentHashMap<>();

    private static final String[] COIN_SYMBOLS = {
        "BANK","PIEVERSE","ALPINE","OG","XAU","CVC","KAT","SOON","MANTRA","LAB","EDGE","PIPPIN","BSB",
        "BASED","MUBARAK","TUT","MMT","F","ARKM","GRVT","PONS","AIOT","AGT","JCT","ZEST","ICNT","MAGIC",
        "ON","TA","PROVE","SKY","AVNT","KGEN","DATAIP","CYS","LIT","DOGE","ELSA","SKR","ESP","SOL","B","MYX",
        "H","IDOL","LTC","TRX","ROSE","IOST","ESPORTS","ALGO","FARTCOIN","KAVA","BAND","RLC","PUMP","ZORA",
        "DOT","GIGGLE","Q","RSR","FLOCK","CARV","BEL","HEMI","COTI","C98","ARPA","NEIRO","PEOPLE","WIF","MANTA",
        "IMX","XAI","API3","GMT","APE","JASMY","INJ","ETHFI","STBL","W","SAGA","SPELL","RARE","HOLO","LUNA2","G",
        "SUN","CL","ZKC","O","1000LUNC","MORPHO","ARB","WET","SPX","ME","AVA","NIGHT","PENGU","LUMIA","FLUID","T",
        "SEI","AIXBT","MINA","AKE","BICO","KMNO","JOE","BLUR","MAV","PENDLE","ALT","CRV","PHA","BILL","FF","YGG",
        "CYBER","BIGTIME","ZKP","WAXP","BREV","POLYX","GAS","POWR","MEME","OPN","ILV","KAS","1000BONK","BCH","SUPER",
        "ETHW","CTR","JUP","LINK","RONIN","XMR","DYM","ENS","NEO","GLM","PORTAL","JST","AXL","METIS","BOME","UNI",
        "RENDER","ZEN","1INCH","ALCH","1000XEC","STABLE","VTHO","DIA","MOODENG","SENT","SONIC","SAFE","1000FLOKI",
        "CETUS","ARIA","AKT","TAKE","ARK","CHILLGUY","BSV","ANIME","CAKE","VIRTUAL","DEEP","TURTLE","TST","USUAL",
        "ZETA","SHELL","PIXEL","NIL","VVV","FORM","PAXG","CHIP","ATH","INIT","LISTA","SKYAI","AWE","HUMA","TNSR",
        "TAO","POPCAT","THE","1000CAT","PLUME","ACT","BEAMX","M","HIVE","LSK","RVN","BIO","BB","TURBO","IO","RPL",
        "POL","1MBABYDOGE","FIDA","ARC","1000000MOG","REZ","BR","SWARMS","TRUMP","AIO","RE","CROSS","DYDX","CAP",
        "CATI","NAORIS","BANANAS31","AR","PNUT","BAN","ORCA","LINEA","MOVE","DEXE","ETH","GRIFFAIN","COOKIE","AERO",
        "S","RAYSOL","ERA","SOLV","XRP","AVAAI","MASK","B2","PARTI","MAVIA","HEI","TRUTH","JELLYJELLY","FRAX","DASH",
        "BZ","OPG","ROBO","BTW","BNB","FLOW","BTC","ATOM","ZIL","XLM","FET","NEWT","SOPH","KNC","COMP","NATGAS","BMT",
        "ASTR","CFX","MERL","YFI","SAPIEN","RUNE","BTR","STX","AVAX","LA","NEAR","SLP","PHAROS","LIGHT","1000PEPE",
        "EDEN","LYN","ONE","MET","RECALL","MTL","4","1000SHIB","BLUAI","APR","GTC","EGLD","RIVER","CTSI","TAIKO",
        "AGLD","BNT","ENJ","IOTX","DOS","SQD","NOM","FIL","RIF","BULLA","IN","EVAA","AXS","TWT","SUI","STEEM","CLO",
        "CHZ","AT","ANKR","SPACE","STO","MEGA","COPPER","DOOD","CHR","SUSHI","MANA","BERA","CELR","AIGENSYN","MARSCOIN",
        "TAC","SLX","TAG","CT","DODOX","ADA","LPT","GRAM","DUSK","THETA","GMX","TIA","TREE","USTC","TRB","GWEI","UAI",
        "TRIA","LDO","ICP","KSM","ONG","UB","USELESS","SSV","ID","HBAR","HAEDAL","US","VELVET","ETC","VET","AUCTION",
        "WLFI","WOO","XAG","ORDI","SFP","BAT","1000RATS","XNY","ACE","ACH","QTUM","CKB","XVS","YB","EDU","ZBT","ZEC",
        "UMA","MOVR","ZRX","PYTH","AAVE","ENA","GRT","SAND","MEW","HMSTR","SANTOS","FLUX","DRIFT","OP","APT","QNT",
        "KAIA","LQTY","XVG","MELANIA","GPS","FHE","RED","SXT","KERNEL","PUNDIX","STRK","ZK","ZRO","GRASS","SCR",
        "GOAT","MOCA","PROM","KAITO","SIREN","WAL","WCT","ASR","A","HYPE","AIN","PLAY","OPEN","XPIN","BLESS","COAI",
        "HANA","ORDER","XAN","CLANKER","BEAT","IRYS","PRL","RAVE","MAGMA","ZAMA","FOGO","ACU","FIGHT","BIRB","INX",
        "AZTEC","CFG","GENIUS","ARX","ALLO","BROCCOLI714","HYPER","XPL","RESOLV","ASTER","KITE","SIGN","HOME","MON",
        "CC","SAHARA","MIRA","EUL","TOWNS","SYRUP","C","DOLO","ALICE","BABY","SOMI","NOT","BARD","SPK","POWER","2Z",
        "BANANA","ENSO","SYN","NXPC","GUN","XTZ","ONT","SKL","HOT","JTO","DOGS","EIGEN","GALA","NMR","CGPT","ZEREBRO",
        "VANA","OGN","CELO","USDC","COW","0G","IOTA","SNX","WLD","1000SATS","ONDO","AEVO","BRETT","LAYER","TLM","KOMA"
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

    // =========================================================================
    // Small helpers
    // =========================================================================
    static int colourOf(double open, double close) { return close > open ? 1 : (close < open ? -1 : 0); }
    static String colName(int c) { return c > 0 ? "GREEN" : (c < 0 ? "RED" : "DOJI"); }
    static String stName(boolean green) { return green ? "GREEN" : "RED"; }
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

    // True if the last candle in `closed` is the most recent COMPLETE tfMin bucket (UTC-aligned, offset 0).
    static boolean lastClosedIsLatest(JSONArray closed, int tfMin, long nowMs) {
        if (closed == null || closed.length() == 0) return false;
        long tfMs = tfMin * 60_000L;
        long lastOpen = candleTimeMs(closed.getJSONObject(closed.length() - 1));
        if (lastOpen <= 0) return false;
        return lastOpen == (nowMs / tfMs) * tfMs - tfMs;
    }

    // Time-aligned aggregation: keeps ONLY complete buckets. Null if timestamps are missing.
    static JSONArray aggregateByTime(JSONArray src, long bucketMs, long srcMs, long offsetMs) {
        if (src == null || src.length() == 0) return null;
        int need = (int) (bucketMs / srcMs);
        JSONArray out = new JSONArray();
        int n = src.length();
        int i = 0;
        while (i < n) {
            long t0 = candleTimeMs(src.getJSONObject(i));
            if (t0 < 0) return null;
            long bucketStart = alignedStart(t0, bucketMs, offsetMs);
            double open = src.getJSONObject(i).getDouble("open");
            double close = open;
            double high = Double.NEGATIVE_INFINITY, low = Double.POSITIVE_INFINITY, vol = 0;
            int count = 0;
            int j = i;
            while (j < n) {
                JSONObject c = src.getJSONObject(j);
                long tj = candleTimeMs(c);
                if (tj < 0 || alignedStart(tj, bucketMs, offsetMs) != bucketStart) break;
                high = Math.max(high, c.getDouble("high"));
                low  = Math.min(low,  c.getDouble("low"));
                vol += c.optDouble("volume", 0);
                close = c.getDouble("close");
                count++;
                j++;
            }
            if (count == need) {
                JSONObject m = new JSONObject();
                m.put("open", open);
                m.put("close", close);
                m.put("high", high);
                m.put("low", low);
                m.put("volume", vol);
                m.put("time", bucketStart);
                out.put(m);
            }
            i = Math.max(j, i + 1);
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

    private static long lastRequestAt = 0;
    private static synchronized void throttle() {
        long now = System.currentTimeMillis();
        long wait = MIN_REQUEST_GAP_MS - (now - lastRequestAt);
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        lastRequestAt = System.currentTimeMillis();
    }

    private static JSONArray getCandlestickRange(String pair, String resolution, long from, long to) {
        try {
            throttle();
            String url = PUBLIC_API_URL + "/market_data/candlesticks"
                    + "?pair=" + pair + "&from=" + from + "&to=" + to
                    + "&resolution=" + resolution + "&pcode=f";
            HttpURLConnection conn = openGet(url);
            int code = conn.getResponseCode();
            if (code == 200) {
                JSONObject r = new JSONObject(readStream(conn.getInputStream()));
                if ("ok".equals(r.optString("s"))) return r.getJSONArray("data");
                System.err.println("  Candle s=" + r.optString("s") + " " + pair + "/" + resolution);
            } else {
                System.err.println("  Candle HTTP " + code + " " + pair + "/" + resolution);
            }
        } catch (Exception e) {
            System.err.println("  getCandlestickRange(" + pair + "/" + resolution + "): " + e.getMessage());
        }
        return null;
    }

    // =========================================================================
    // HIGHER-TIMEFRAME STATE (closed candles only): Supertrend 1H/2H/3H/4H + closed 1H/2H colours
    // =========================================================================
    static class HtfState {
        boolean valid;
        long boundary;                                   // 1H bucket start this state was computed for
        int side;                                        // +1 LONG candidate, -1 SHORT candidate, 0 none
        final boolean[] stGreen = new boolean[4];        // index 0..3 = 1H..4H
        final int[] closedColour = new int[4];
        final long[] closedOpen = new long[4];
        String reason = "";
    }

    static HtfState evaluateHtf(JSONArray closed5, long nowMs) {
        HtfState h = new HtfState();
        h.boundary = alignedStart(nowMs, HOUR_MS, HTF_ALIGN_OFFSET_MS);
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 4; k++) {
            long tfMs = (k + 1) * HOUR_MS;
            JSONArray agg = aggregateByTime(closed5, tfMs, FIVE_MIN_MS, HTF_ALIGN_OFFSET_MS);
            int cnt = agg == null ? 0 : agg.length();
            if (cnt < HTF_MIN_BARS) {
                h.reason = (k + 1) + "H not enough closed candles (" + cnt + "/" + HTF_MIN_BARS + ")";
                return h;
            }
            JSONObject last = agg.getJSONObject(cnt - 1);
            long lastOpen = candleTimeMs(last);
            long expected = alignedStart(nowMs, tfMs, HTF_ALIGN_OFFSET_MS) - tfMs;
            if (lastOpen != expected) {
                h.reason = (k + 1) + "H latest closed candle missing/stale (have " + fmtTime(lastOpen) + ", expected " + fmtTime(expected) + ")";
                return h;
            }
            double[] cl = extractCloses(agg), hi = extractHighs(agg), lo = extractLows(agg);
            boolean[] st = calcSupertrend(hi, lo, cl, ST_PERIOD, ST_MULTIPLIER);
            h.stGreen[k] = st[st.length - 1];
            h.closedColour[k] = colourOf(last.getDouble("open"), last.getDouble("close"));
            h.closedOpen[k] = lastOpen;
            if (k > 0) sb.append(" | ");
            sb.append(String.format("%dH[ST=%s, last CLOSED candle %s @%s]", k + 1, stName(h.stGreen[k]),
                    colName(h.closedColour[k]), fmtTime(lastOpen)));
        }
        boolean allRed = !h.stGreen[0] && !h.stGreen[1] && !h.stGreen[2] && !h.stGreen[3];
        boolean allGreen = h.stGreen[0] && h.stGreen[1] && h.stGreen[2] && h.stGreen[3];
        if (allRed && h.closedColour[0] == 1 && h.closedColour[1] == 1) h.side = 1;
        else if (allGreen && h.closedColour[0] == -1 && h.closedColour[1] == -1) h.side = -1;
        h.valid = true;
        h.reason = sb + " -> " + (h.side > 0 ? "LONG candidate" : (h.side < 0 ? "SHORT candidate" : "no setup"));
        return h;
    }

    private static HtfState refreshHtfFor(String pair) {
        for (int attempt = 1; attempt <= HTF_REFRESH_RETRIES; attempt++) {
            long nowMs = System.currentTimeMillis();
            JSONArray closed5 = dropLastIfForming(fetchCandlesPaged(pair, "5", 5, HTF_FETCH_5M_BARS + 1));
            if (closed5 == null || closed5.length() == 0 || !lastClosedIsLatest(closed5, 5, nowMs)) {
                sleepMs(HTF_RETRY_SLEEP_MS);      // data lag right after the boundary -> retry
                continue;
            }
            HtfState h = evaluateHtf(closed5, nowMs);
            htfCache.put(pair, h);
            return h;
        }
        HtfState bad = new HtfState();
        bad.reason = "5M data unavailable or stale after retries";
        htfCache.put(pair, bad);
        return bad;
    }

    private static void refreshAllHtf(ExecutorService pool) throws InterruptedException {
        long t0 = System.currentTimeMillis();
        List<Callable<HtfState>> tasks = new ArrayList<>();
        for (String pair : COINS_TO_TRADE) tasks.add(() -> refreshHtfFor(pair));
        List<Future<HtfState>> results = pool.invokeAll(tasks);
        int valid = 0, longs = 0, shorts = 0, bad = 0;
        StringBuilder cands = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            try {
                HtfState h = results.get(i).get();
                if (!h.valid) { bad++; continue; }
                valid++;
                if (h.side > 0) { longs++; cands.append(' ').append(COINS_TO_TRADE[i]).append("(L)"); }
                if (h.side < 0) { shorts++; cands.append(' ').append(COINS_TO_TRADE[i]).append("(S)"); }
            } catch (ExecutionException e) {
                bad++;
            }
        }
        System.out.println("[HTF] refresh done in " + (System.currentTimeMillis() - t0) / 1000 + "s: valid=" + valid
                + " LONG-candidates=" + longs + " SHORT-candidates=" + shorts + " no-data=" + bad
                + (cands.length() > 0 ? " |" + cands : ""));
    }

    // Background refresher: once at startup, then once per new 1H candle (closed-candle data only).
    private static void startHtfRefresher() {
        Thread t = new Thread(() -> {
            ExecutorService pool = Executors.newFixedThreadPool(HTF_REFRESH_THREADS, r -> {
                Thread w = new Thread(r, "htf-worker");
                w.setDaemon(true);
                return w;
            });
            boolean first = true;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (!first) {
                        long now = System.currentTimeMillis();
                        long next = alignedStart(now, HOUR_MS, HTF_ALIGN_OFFSET_MS) + HOUR_MS + HTF_REFRESH_DELAY_MS;
                        Thread.sleep(Math.max(1000L, next - now));
                    }
                    first = false;
                    refreshAllHtf(pool);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable th) {
                    System.err.println("[HTF] refresher error: " + th.getMessage());
                }
            }
            pool.shutdownNow();
        }, "htf-refresher");
        t.setDaemon(true);
        t.start();
    }

    // =========================================================================
    // DEVELOPING 3H / 4H candle colour (current price vs the candle's actual open) — provisional filter only
    // =========================================================================
    static class DevResult {
        boolean ok;
        String reason = "";
        long start3, start4;
        double open3, open4, price;
        int col3, col4;
    }

    static double openAt(JSONArray raw5, long startMs) {
        if (raw5 == null) return Double.NaN;
        for (int i = raw5.length() - 1; i >= 0; i--) {
            JSONObject c = raw5.getJSONObject(i);
            long t = candleTimeMs(c);
            if (t == startMs) return c.getDouble("open");
            if (t < startMs) break;
        }
        return Double.NaN;
    }

    // raw5 = 5M candles INCLUDING the forming one (only used to read the open of the developing bucket).
    static DevResult evalDeveloping(JSONArray raw5, long nowMs, double price) {
        DevResult d = new DevResult();
        d.start3 = alignedStart(nowMs, 3 * HOUR_MS, HTF_ALIGN_OFFSET_MS);
        d.start4 = alignedStart(nowMs, 4 * HOUR_MS, HTF_ALIGN_OFFSET_MS);
        d.open3 = openAt(raw5, d.start3);
        d.open4 = openAt(raw5, d.start4);
        if (Double.isNaN(d.open3) || Double.isNaN(d.open4)) {
            d.reason = "developing candle open unavailable (no 5M candle at " + fmtTime(Double.isNaN(d.open3) ? d.start3 : d.start4) + ")";
            return d;
        }
        if (price <= 0) { d.reason = "no current price"; return d; }
        d.price = price;
        d.col3 = colourOf(d.open3, price);
        d.col4 = colourOf(d.open4, price);
        d.ok = true;
        return d;
    }

    static boolean devMatches(int col3, int col4, boolean isLong) {
        int want = isLong ? 1 : -1;
        return col3 == want && col4 == want;
    }

    // Re-check right before entry. Returns null if still valid, otherwise the cancel reason.
    static String recheckDeveloping(boolean isLong, DevResult dev, double px, long nowMs) {
        if (alignedStart(nowMs, 3 * HOUR_MS, HTF_ALIGN_OFFSET_MS) != dev.start3
                || alignedStart(nowMs, 4 * HOUR_MS, HTF_ALIGN_OFFSET_MS) != dev.start4)
            return "3H/4H developing candle rolled over to a new candle - signal is stale";
        if (px <= 0) return "no current price for developing-candle re-check";
        int c3 = colourOf(dev.open3, px), c4 = colourOf(dev.open4, px);
        if (!devMatches(c3, c4, isLong))
            return String.format("developing candle colour changed before entry (3H=%s 4H=%s, price=%.6f)", colName(c3), colName(c4), px);
        return null;
    }

    // =========================================================================
    // 5M BREAKOUT of the previous confirmed swing high / low (closed candles only)
    // =========================================================================
    static class Breakout {
        boolean ok;
        double level;
        int pivotIdx = -1;
        String reason = "";
    }

    // hi/lo/cl = CLOSED 5M candles, oldest first; the last element is the signal candle.
    // A swing high/low is "confirmed" when `pivotBars` candles on each side are strictly lower highs / higher lows.
    static Breakout findBreakout(double[] hi, double[] lo, double[] cl, boolean isLong, int pivotBars, int lookback) {
        Breakout b = new Breakout();
        int n = cl.length;
        if (n < pivotBars * 2 + 4) { b.reason = "not enough 5M candles"; return b; }
        int maxPivot = n - 2 - pivotBars;                    // right-side candles must all be before the signal candle
        int minPivot = Math.max(pivotBars, n - 1 - lookback);
        int found = -1;
        for (int i = maxPivot; i >= minPivot && found < 0; i--) {
            boolean pivot = true;
            for (int k = 1; k <= pivotBars && pivot; k++) {
                if (isLong) { if (hi[i] <= hi[i - k] || hi[i] <= hi[i + k]) pivot = false; }
                else        { if (lo[i] >= lo[i - k] || lo[i] >= lo[i + k]) pivot = false; }
            }
            if (pivot) found = i;
        }
        if (found < 0) {
            b.reason = "no confirmed swing " + (isLong ? "high" : "low") + " in last " + lookback + " 5M candles";
            return b;
        }
        double level = isLong ? hi[found] : lo[found];
        b.level = level;
        b.pivotIdx = found;
        for (int j = found + 1; j <= n - 2; j++) {
            if (isLong ? cl[j] > level : cl[j] < level) {
                b.reason = String.format("swing %s %.6f was already broken earlier - not a fresh breakout", isLong ? "high" : "low", level);
                return b;
            }
        }
        double last = cl[n - 1];
        b.ok = isLong ? last > level : last < level;
        b.reason = String.format("swing %s=%.6f lastClose=%.6f", isLong ? "high" : "low", level, last);
        return b;
    }

    // =========================================================================
    // Fixed SL / TP from the ACTUAL average entry price
    // =========================================================================
    static class SlTp {
        boolean ok;
        double sl, tp, risk;
        String reason = "";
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

    // =========================================================================
    // Quantity: precision, minimum quantity / notional validation
    // =========================================================================
    static class QtyResult {
        double qty;
        String reason = "";
    }

    // Instrument field names (quantity_increment / min_quantity / min_notional / max_quantity) are read defensively:
    // a missing field simply skips that check. The first instrument's keys are printed at startup so you can verify.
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

    // One signal per symbol+direction per closed 5M candle. Returns false if this candle was already signalled.
    static boolean registerSignal(Map<String, Long> registry, String key, long candleOpen) {
        Long prev = registry.get(key);
        if (prev != null && prev == candleOpen) return false;
        registry.put(key, candleOpen);
        return true;
    }

    // =========================================================================
    // Main loop — one cycle per minute (aligned to the minute boundary + a few seconds)
    // =========================================================================
    public static void main(String[] args) {
        if (args.length > 0 && "--selftest".equals(args[0])) {
            System.exit(selfTest() ? 0 : 1);
            return;
        }
        System.out.println("=== Bot starting | MODE=" + (LIVE_TRADING_ENABLED ? "LIVE" : "PAPER (live trading disabled)")
                + " | multi-TF counter-Supertrend 1H/2H/3H/4H + 15M EMA + 5M swing breakout"
                + " | SL=" + FIXED_SL_PERCENT + "% TP=" + FIXED_TP_PERCENT + "% | liquid list=" + USE_LIQUID_LIST
                + " (" + COINS_TO_TRADE.length + " symbols) ===");
        if (TRAILING_ENABLED) System.out.println("[WARN] TRAILING_ENABLED=true but trailing is not implemented in this strategy version - ignored");
        if (LIVE_TRADING_ENABLED && (API_KEY == null || API_SECRET == null)) {
            System.err.println("FATAL: LIVE_TRADING_ENABLED but DELTA_API_KEY / DELTA_API_SECRET are not set");
            return;
        }
        initInstrumentCache();
        startHtfRefresher();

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
            manageOpenTrades(active);
        } else {
            active = new HashSet<>();
            updatePaperTrades();
        }

        if (active.size() + paperTrades.size() >= MAX_OPEN_POSITIONS) {
            System.out.println("MAX_OPEN_POSITIONS reached — skipping entries.");
        } else {
            runEntryScan(active);
        }
        if (LIVE_TRADING_ENABLED) ensureTpSlForOpenPositions();  // ALWAYS runs — protection never depends on entry filters
    }

    private static void reject(Map<String, Integer> counts, String reason) { counts.merge(reason, 1, Integer::sum); }

    private static void runEntryScan(Set<String> active) {
        Map<String, Integer> rej = new TreeMap<>();
        int candidates = 0, signals = 0;
        long cycleNow = System.currentTimeMillis();
        long curBoundary = alignedStart(cycleNow, HOUR_MS, HTF_ALIGN_OFFSET_MS);

        for (String pair : COINS_TO_TRADE) {
            try {
                if (active.size() + paperTrades.size() >= MAX_OPEN_POSITIONS) break;
                if (active.contains(pair) || paperTrades.containsKey(pair)) continue;   // no duplicate position per symbol
                if (System.currentTimeMillis() - lastTradeTime.getOrDefault(pair, 0L) < COOLDOWN_MS) continue;

                HtfState h = htfCache.get(pair);
                if (h == null || !h.valid) { reject(rej, "noHtfData"); continue; }
                if (h.boundary != curBoundary) { reject(rej, "htfNotRefreshedThisHour"); continue; }
                if (h.side == 0) { reject(rej, "noHtfSetup"); continue; }
                candidates++;
                boolean isLong = h.side > 0;
                String dir = isLong ? "LONG" : "SHORT";
                String sigKey = pair + "|" + dir;

                long now = System.currentTimeMillis();
                long expected5 = alignedStart(now, FIVE_MIN_MS, 0L) - FIVE_MIN_MS;
                Long prevSig = lastSignalCandle.get(sigKey);
                if (prevSig != null && prevSig == expected5) { reject(rej, "duplicateSignal"); continue; }

                JSONArray raw5 = fetchCandlesPaged(pair, "5", 5, ENTRY_FETCH_5M + 1);
                JSONArray c5 = dropLastIfForming(raw5);
                if (c5 == null || c5.length() < ENTRY_MIN_BARS_5M) { reject(rej, "data5m"); continue; }
                if (!lastClosedIsLatest(c5, 5, now)) { reject(rej, "stale5m"); continue; }
                long lastOpen5 = candleTimeMs(c5.getJSONObject(c5.length() - 1));
                long ageMs = now - (lastOpen5 + FIVE_MIN_MS);
                if (ageMs > ENTRY_MAX_AGE_MS) { reject(rej, "lateSignalCandle"); continue; }

                // ---- 7. 5M swing breakout (closed candles) ----
                Breakout b = findBreakout(extractHighs(c5), extractLows(c5), extractCloses(c5), isLong, SWING_PIVOT_BARS, SWING_LOOKBACK_5M);
                String d5 = String.format("5M[CLOSED @%s] %s breakout=%s", fmtTime(lastOpen5), b.reason, b.ok);
                if (!b.ok) { reject(rej, "no5mBreakout"); logCandidate(pair, dir, h, d5, "REJECT: no 5M breakout"); continue; }

                // ---- 6. 15M EMA9/EMA21 (closed 15M candles) ----
                JSONArray c15 = aggregateByTime(c5, FIFTEEN_MIN_MS, FIVE_MIN_MS, 0L);
                if (c15 == null || c15.length() < EMA15_MIN_BARS || !lastClosedIsLatest(c15, 15, now)) {
                    reject(rej, "data15m");
                    logCandidate(pair, dir, h, d5, "REJECT: 15M closed data insufficient/stale");
                    continue;
                }
                double[] cl15 = extractCloses(c15);
                double ema9 = calcEMA(cl15, EMA_FAST), ema21 = calcEMA(cl15, EMA_SLOW);
                boolean emaOk = isLong ? ema9 > ema21 : ema9 < ema21;
                d5 += String.format(" | 15M[CLOSED @%s] EMA9=%.6f EMA21=%.6f ok=%s",
                        fmtTime(candleTimeMs(c15.getJSONObject(c15.length() - 1))), ema9, ema21, emaOk);
                if (!emaOk) { reject(rej, "ema15mMismatch"); logCandidate(pair, dir, h, d5, "REJECT: 15M EMA not confirming"); continue; }

                // ---- 4/5. developing 3H + 4H candle colours (provisional filter) ----
                double price = getLastPrice(pair);
                DevResult dev = evalDeveloping(raw5, now, price);
                if (!dev.ok) { reject(rej, "devCandleUnavailable"); logCandidate(pair, dir, h, d5, "REJECT: " + dev.reason); continue; }
                d5 += String.format(" | 3H[DEVELOPING open@%s=%.6f] %s | 4H[DEVELOPING open@%s=%.6f] %s | price=%.6f",
                        fmtTime(dev.start3), dev.open3, colName(dev.col3), fmtTime(dev.start4), dev.open4, colName(dev.col4), dev.price);
                if (!devMatches(dev.col3, dev.col4, isLong)) {
                    reject(rej, "devCandleColour");
                    logCandidate(pair, dir, h, d5, "REJECT: developing 3H/4H colour not " + (isLong ? "GREEN" : "RED"));
                    continue;
                }

                // ---- all conditions satisfied ----
                if (!registerSignal(lastSignalCandle, sigKey, lastOpen5)) { reject(rej, "duplicateSignal"); continue; }
                signals++;
                logCandidate(pair, dir, h, d5, "SIGNAL");
                String ctx = String.format("ema15=%.6f/%.6f swing=%.6f", ema9, ema21, b.level);
                handleSignal(pair, isLong, dev, ctx, active);
            } catch (Exception ex) {
                System.err.println("Error on " + pair + ": " + ex.getMessage());
            }
        }
        System.out.println("=== Scan complete | mode=" + (LIVE_TRADING_ENABLED ? "LIVE" : "PAPER") + " htfCandidates=" + candidates
                + " signals=" + signals + " | rejections=" + rej + " ===");
    }

    private static void logCandidate(String pair, String dir, HtfState h, String detail, String outcome) {
        System.out.println("  [CAND] " + pair + " [" + dir + "] " + h.reason + " | " + detail + " | -> " + outcome);
    }

    private static void handleSignal(String pair, boolean isLong, DevResult dev, String ctx, Set<String> active) {
        double px = getLastPrice(pair);
        String cancel = recheckDeveloping(isLong, dev, px, System.currentTimeMillis());
        if (cancel != null) {
            System.out.println("SIGNAL CANCELLED - " + pair + " [" + (isLong ? "LONG" : "SHORT") + "] - " + cancel);
            return;
        }
        if (LIVE_TRADING_ENABLED) executeEntry(pair, isLong, dev, ctx, active);
        else paperEntry(pair, isLong, px, ctx);
    }

    // =========================================================================
    // PAPER trading (default): simulated entry at the signal price, SL/TP resolved from 1M candles
    // =========================================================================
    private static void paperEntry(String pair, boolean isLong, double price, String ctx) {
        SlTp s = computeFixedSlTp(isLong, price, getTickSize(pair));
        if (!s.ok) { System.out.println("[PAPER] SKIP - " + pair + " - " + s.reason); return; }
        PaperTrade p = new PaperTrade();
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
                JSONArray closed = dropLastIfForming(fetchCandlesPaged(pair, "1", 1, minutes));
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
                if (result == null && now - p.openedMs > PAPER_MAX_HOLD_MS) {
                    double px = getLastPrice(pair);
                    result = "TIMEOUT";
                    exitPx = px > 0 ? px : p.entry;
                }
                if (result != null) {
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
    // LIVE order execution — limit order, ACTUAL average fill, partial-fill handling,
    // SL/TP computed from the average fill, exchange-side protection that must be confirmed.
    // =========================================================================
    private static boolean executeEntry(String pair, boolean isLong, DevResult dev, String ctx, Set<String> active) {
        try {
            double currentPrice = getLastPrice(pair);
            String cancel = recheckDeveloping(isLong, dev, currentPrice, System.currentTimeMillis());
            if (cancel != null) {
                System.out.println("SIGNAL CANCELLED - " + pair + " - " + cancel);
                return false;
            }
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

            System.out.println("\n==== " + pair + " — " + (isLong ? "LONG" : "SHORT") + " (counter-Supertrend) ====");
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

            double entry = getEntryPrice(pair, orderId);
            if (entry <= 0) {
                // Never leave a live limit order behind: cancel it, then check whether it filled in the meantime.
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

            // Partial fill: stop the remainder from filling later at a different price, then use the FINAL average price.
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
            System.out.printf("  Entry=%.6f SL=%.6f TP=%.6f Risk=%.6f SL%%=%.2f TP%%=%.2f%n",
                    avgEntry, fin.sl, fin.tp, fin.risk, FIXED_SL_PERCENT, FIXED_TP_PERCENT);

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
            tradeState.put(pair, trade);
            active.add(pair);
            return true;
        } catch (Exception e) {
            System.err.println("executeEntry " + pair + ": " + e.getMessage());
            return false;
        }
    }

    // Cancels an open futures order (endpoint: orders/cancel with timestamp + id). Verify the response format once on a
    // real unfilled order. Cancelling an already-filled order returns an error, which callers tolerate.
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

    // Emergency exit used only when protection cannot be established (endpoint: positions/exit with timestamp + id).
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
        for (Iterator<Map.Entry<String, TradeInfo>> it = tradeState.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, TradeInfo> en = it.next();
            if (active.contains(en.getKey())) continue;
            double px = getLastPrice(en.getKey());
            logClosedTrade(en.getKey(), en.getValue(), px);
            it.remove();
        }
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
        String exit = classifyExit(t, lastPx);
        double[] m = mfeMaeR(t);
        long heldMin = t.openedMs > 0 ? (System.currentTimeMillis() - t.openedMs) / 60_000L : -1;
        System.out.printf("[CLOSED] %s %s exit=%s entry=%.6f sl=%.6f tp=%.6f lastPx=%.6f held=%dmin MFE=%.2fR MAE=%.2fR | %s%n",
                pair, t.isLong ? "LONG" : "SHORT", exit, t.entry, t.sl, t.tp, lastPx, heldMin, m[0], m[1], t.ctx);
        if (!LOG_TRADES_CSV) return;
        try {
            File f = new File(TRADE_LOG_FILE);
            boolean fresh = !f.exists();
            try (PrintWriter pw = new PrintWriter(new FileWriter(f, true))) {
                if (fresh) pw.println("closed_utc,pair,direction,exit_approx,entry,initial_sl,final_sl,tp,last_price,held_min,mfe_r,mae_r,context");
                pw.printf("%s,%s,%s,%s,%.8f,%.8f,%.8f,%.8f,%.8f,%d,%.2f,%.2f,\"%s\"%n",
                        Instant.now(), pair, t.isLong ? "LONG" : "SHORT", exit, t.entry, t.initialSl, t.sl, t.tp,
                        lastPx, heldMin, m[0], m[1], t.ctx);
            }
        } catch (Exception e) {
            System.err.println("trade log write failed: " + e.getMessage());
        }
    }

    // Tracks MFE/MAE for open trades (fixed SL/TP stay on the exchange; nothing is modified here).
    private static void manageOpenTrades(Set<String> active) {
        for (String pair : active) {
            TradeInfo t = tradeState.get(pair);
            if (t == null || t.risk <= 0) continue;
            double px = getLastPrice(pair);
            if (px <= 0) continue;
            t.maxPrice = Math.max(t.maxPrice, px);
            t.minPrice = Math.min(t.minPrice, px);
        }
    }

    // =========================================================================
    // Reliability-only safety sweep: restores MISSING TP/SL only, never modifies one that is set.
    // =========================================================================
    private static void ensureTpSlForOpenPositions() {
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

                System.out.println("  [SWEEP] " + pair + " missing TP and/or SL — restoring fixed protection...");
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
                    System.out.println("  [SWEEP] " + pair + " — no recorded trade state (likely restart); using fixed % from average entry");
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

    // =========================================================================
    // Indicators
    // =========================================================================
    static boolean[] calcSupertrend(double[] hi, double[] lo, double[] cl, int period, double multiplier) {
        int n = cl.length;
        boolean[] bullish = new boolean[n];
        if (n < period + 1) { Arrays.fill(bullish, true); return bullish; }
        double[] atrArr    = calcATRSeries(hi, lo, cl, period);
        double[] upperBand = new double[n];
        double[] lowerBand = new double[n];
        for (int i = period; i < n; i++) {
            double hl2        = (hi[i] + lo[i]) / 2.0;
            double basicUpper = hl2 + multiplier * atrArr[i];
            double basicLower = hl2 - multiplier * atrArr[i];
            if (i == period) {
                upperBand[i] = basicUpper; lowerBand[i] = basicLower;
            } else {
                upperBand[i] = (basicUpper < upperBand[i-1] || cl[i-1] > upperBand[i-1]) ? basicUpper : upperBand[i-1];
                lowerBand[i] = (basicLower > lowerBand[i-1] || cl[i-1] < lowerBand[i-1]) ? basicLower : lowerBand[i-1];
            }
            if (i == period) bullish[i] = cl[i] > (hi[i] + lo[i]) / 2.0;
            else bullish[i] = bullish[i-1] ? cl[i] >= lowerBand[i] : cl[i] > upperBand[i];
        }
        for (int i = 0; i < period; i++) bullish[i] = bullish[period];
        return bullish;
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

    static double calcEMA(double[] d, int period) {
        if (d.length < period) return 0;
        double k = 2.0 / (period + 1), ema = 0;
        for (int i = 0; i < period; i++) ema += d[i];
        ema /= period;
        for (int i = period; i < d.length; i++) ema = d[i] * k + ema * (1 - k);
        return ema;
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

    static double[] extractCloses(JSONArray a) {
        double[] o = new double[a.length()];
        for (int i = 0; i < a.length(); i++) o[i] = a.getJSONObject(i).getDouble("close");
        return o;
    }
    static double[] extractHighs(JSONArray a) {
        double[] o = new double[a.length()];
        for (int i = 0; i < a.length(); i++) o[i] = a.getJSONObject(i).getDouble("high");
        return o;
    }
    static double[] extractLows(JSONArray a) {
        double[] o = new double[a.length()];
        for (int i = 0; i < a.length(); i++) o[i] = a.getJSONObject(i).getDouble("low");
        return o;
    }

    // =========================================================================
    // Exchange plumbing (unchanged except getActivePositions returns null on API failure)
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
            JSONArray arr = resp.startsWith("[") ? new JSONArray(resp) : new JSONArray().put(new JSONObject(resp));
            System.out.println("=== Open Positions (" + arr.length() + ") ===");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p    = arr.getJSONObject(i);
                String    pair  = p.optString("pair", "");
                boolean isActive = p.optDouble("active_pos", 0) > 0
                        || p.optDouble("locked_margin", 0) > 0
                        || p.optDouble("avg_price", 0) > 0
                        || p.optDouble("take_profit_trigger", 0) > 0
                        || p.optDouble("stop_loss_trigger", 0) > 0;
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

    // =========================================================================
    // OFFLINE SELF-TESTS (no network, no API keys):  --selftest
    // =========================================================================
    private static int testsRun = 0, testsFailed = 0;

    private static void check(String name, boolean cond) {
        testsRun++;
        if (!cond) testsFailed++;
        System.out.println((cond ? "  PASS  " : "  FAIL  ") + name);
    }

    private static JSONObject candle(long t, double o, double h, double l, double c) {
        JSONObject j = new JSONObject();
        j.put("time", t); j.put("open", o); j.put("high", h); j.put("low", l); j.put("close", c); j.put("volume", 1.0);
        return j;
    }

    // 5M candles ending at `boundary - 5min`. path(i) gives the close of candle i (0..n-1); candle opens at the previous close.
    private static JSONArray series5(long boundary, int n, java.util.function.IntToDoubleFunction path) {
        JSONArray a = new JSONArray();
        double prev = path.applyAsDouble(0);
        for (int i = 0; i < n; i++) {
            long t = boundary - (long) (n - i) * FIVE_MIN_MS;
            double c = path.applyAsDouble(i);
            a.put(candle(t, prev, Math.max(prev, c) + 0.02, Math.min(prev, c) - 0.02, c));
            prev = c;
        }
        return a;
    }

    static boolean selfTest() {
        testsRun = 0; testsFailed = 0;
        long boundary = (1_760_000_000_000L / (12 * HOUR_MS)) * (12 * HOUR_MS);   // multiple of 1H,2H,3H,4H
        long now = boundary + 20_000L;
        int n = HTF_FETCH_5M_BARS;
        int tail = 24;                                                             // last 2 hours move against the trend

        System.out.println("[Test] LONG setup: all Supertrend RED, closed 1H/2H GREEN");
        JSONArray down = series5(boundary, n, i -> i < n - tail ? 200.0 - 100.0 * i / (n - tail) : 100.0 + 0.6 * (i - (n - tail) + 1) / tail);
        HtfState hl = evaluateHtf(down, now);
        check("HTF valid", hl.valid);
        check("1H..4H Supertrend all RED", !hl.stGreen[0] && !hl.stGreen[1] && !hl.stGreen[2] && !hl.stGreen[3]);
        check("closed 1H and 2H candles GREEN", hl.closedColour[0] == 1 && hl.closedColour[1] == 1);
        check("side = LONG candidate", hl.side == 1);

        System.out.println("[Test] SHORT setup: all Supertrend GREEN, closed 1H/2H RED");
        JSONArray up = series5(boundary, n, i -> i < n - tail ? 100.0 + 100.0 * i / (n - tail) : 200.0 - 0.6 * (i - (n - tail) + 1) / tail);
        HtfState hs = evaluateHtf(up, now);
        check("1H..4H Supertrend all GREEN", hs.valid && hs.stGreen[0] && hs.stGreen[1] && hs.stGreen[2] && hs.stGreen[3]);
        check("closed 1H and 2H candles RED", hs.closedColour[0] == -1 && hs.closedColour[1] == -1);
        check("side = SHORT candidate", hs.side == -1);

        System.out.println("[Test] No setup: trend simply continues (closed 1H/2H candles agree with Supertrend)");
        HtfState hn = evaluateHtf(series5(boundary, n, i -> 100.0 + 100.0 * i / n), now);
        check("no side", hn.valid && hn.side == 0);

        System.out.println("[Test] Incomplete candle: newest 5M candle missing -> latest 1H bucket incomplete");
        JSONArray cut = new JSONArray();
        for (int i = 0; i < down.length() - 1; i++) cut.put(down.getJSONObject(i));
        HtfState hi2 = evaluateHtf(cut, now);
        check("rejected (not valid)", !hi2.valid && hi2.reason.contains("latest closed candle"));

        System.out.println("[Test] Candle aggregation (complete buckets only, time-aligned)");
        long b15 = (boundary / FIFTEEN_MIN_MS) * FIFTEEN_MIN_MS;
        JSONArray five = new JSONArray();
        five.put(candle(b15 - FIVE_MIN_MS, 1, 2, 0.5, 1.5));                         // belongs to an incomplete earlier bucket
        for (int i = 0; i < 3; i++) five.put(candle(b15 + i * FIVE_MIN_MS, 10 + i, 20 + i, 5 + i, 11 + i));
        JSONArray agg = aggregateByTime(five, FIFTEEN_MIN_MS, FIVE_MIN_MS, 0L);
        check("only the complete 15M bucket kept", agg != null && agg.length() == 1);
        check("OHLC merged correctly", agg != null && agg.getJSONObject(0).getDouble("open") == 10
                && agg.getJSONObject(0).getDouble("close") == 13 && agg.getJSONObject(0).getDouble("high") == 22
                && agg.getJSONObject(0).getDouble("low") == 5);

        System.out.println("[Test] Developing candle colour + candle-colour reversal before entry");
        long nowDev = boundary + 2 * HOUR_MS + 40_000L;
        long s3 = alignedStart(nowDev, 3 * HOUR_MS, 0), s4 = alignedStart(nowDev, 4 * HOUR_MS, 0);
        JSONArray rawDev = new JSONArray();
        for (long t = alignedStart(nowDev, FIVE_MIN_MS, 0) - 6 * HOUR_MS; t <= alignedStart(nowDev, FIVE_MIN_MS, 0); t += FIVE_MIN_MS)
            rawDev.put(candle(t, 100, 101, 99, 100));
        DevResult dUp = evalDeveloping(rawDev, nowDev, 101.0);
        check("price above both opens -> GREEN/GREEN", dUp.ok && dUp.col3 == 1 && dUp.col4 == 1);
        check("LONG matches GREEN/GREEN, SHORT does not", devMatches(dUp.col3, dUp.col4, true) && !devMatches(dUp.col3, dUp.col4, false));
        check("re-check passes while colours hold", recheckDeveloping(true, dUp, 100.5, nowDev + 30_000L) == null);
        check("re-check cancels when price falls below the open", recheckDeveloping(true, dUp, 99.5, nowDev + 30_000L) != null);
        check("re-check cancels when the 3H/4H bucket rolled over", recheckDeveloping(true, dUp, 101.0, s3 + 3 * HOUR_MS + 5_000L) != null);
        check("equal price (DOJI) is not GREEN or RED", colourOf(100, 100) == 0 && !devMatches(0, 1, true));
        JSONArray gap = new JSONArray();
        for (int i = 0; i < rawDev.length(); i++) if (candleTimeMs(rawDev.getJSONObject(i)) != s4) gap.put(rawDev.getJSONObject(i));
        check("missing 5M candle at the 4H open -> rejected", !evalDeveloping(gap, nowDev, 101.0).ok);

        System.out.println("[Test] 5M swing breakout (closed candles, fresh break only)");
        double[] hiL = {5, 6, 7, 9, 7, 6, 5, 5.5, 5.2, 5.1, 5.3, 9.5};
        double[] clL = {5, 5.5, 6.5, 8.5, 6.5, 5.5, 5, 5.2, 5.1, 5.0, 5.2, 9.2};
        double[] loL = new double[hiL.length];
        for (int i = 0; i < hiL.length; i++) loL[i] = hiL[i] - 0.5;
        Breakout bl = findBreakout(hiL, loL, clL, true, 2, 10);
        check("LONG: close above confirmed swing high (9.0)", bl.ok && Math.abs(bl.level - 9.0) < 1e-9);
        double[] clNo = clL.clone(); clNo[clNo.length - 1] = 8.9;
        check("LONG: close below the swing high -> no breakout", !findBreakout(hiL, loL, clNo, true, 2, 10).ok);
        double[] clOld = clL.clone(); clOld[7] = 9.1;
        check("LONG: level already broken earlier -> not fresh", !findBreakout(hiL, loL, clOld, true, 2, 10).ok);
        double[] hiS = new double[hiL.length], loS = new double[hiL.length], clS = new double[hiL.length];
        for (int i = 0; i < hiL.length; i++) { hiS[i] = 20 - loL[i]; loS[i] = 20 - hiL[i]; clS[i] = 20 - clL[i]; }
        Breakout bs = findBreakout(hiS, loS, clS, false, 2, 10);
        check("SHORT: close below confirmed swing low (11.0)", bs.ok && Math.abs(bs.level - 11.0) < 1e-9);

        System.out.println("[Test] Fixed SL / TP from the actual average entry");
        SlTp l = computeFixedSlTp(true, 100.0, 0.01), s = computeFixedSlTp(false, 100.0, 0.01);
        check("LONG SL=99.00 TP=101.20", l.ok && Math.abs(l.sl - 99.0) < 1e-9 && Math.abs(l.tp - 101.2) < 1e-9);
        check("SHORT SL=101.00 TP=98.80", s.ok && Math.abs(s.sl - 101.0) < 1e-9 && Math.abs(s.tp - 98.8) < 1e-9);
        SlTp avg = computeFixedSlTp(true, 102.5, 0.5);
        check("tick rounding keeps SL/TP on the correct side", avg.ok && avg.sl < 102.5 && avg.tp > 102.5);

        System.out.println("[Test] Duplicate signal protection");
        Map<String, Long> reg = new HashMap<>();
        check("first signal accepted", registerSignal(reg, "B-BTC_USDT|LONG", 1000L));
        check("same candle, same direction rejected", !registerSignal(reg, "B-BTC_USDT|LONG", 1000L));
        check("next 5M candle accepted", registerSignal(reg, "B-BTC_USDT|LONG", 1300000L));
        check("other direction is tracked separately", registerSignal(reg, "B-BTC_USDT|SHORT", 1000L));

        System.out.println("[Test] Quantity precision / minimum size validation");
        JSONObject inst = new JSONObject("{\"quantity_increment\":0.1,\"min_quantity\":1,\"min_notional\":5}");
        check("12.34 floors to 12.3", Math.abs(sizeQuantity(12.34, 100, false, inst).qty - 12.3) < 1e-9);
        check("0.57 rejected (below min quantity)", sizeQuantity(0.57, 100, false, inst).qty == 0);
        check("notional below minimum rejected", sizeQuantity(1.0, 1.0, false, inst).qty == 0);
        check("integer-only pair floors to whole units", sizeQuantity(7.9, 1, true, null).qty == 7.0);
        check("quantity rounding to 0 rejected", sizeQuantity(0.004, 1, false, null).qty == 0);

        System.out.println("[Test] Partial fill + API failure helpers");
        check("filled 40% of 10 = partial", isPartialFill(10, 4));
        check("fully filled is not partial", !isPartialFill(10, 10));
        check("no fill is not 'partial'", !isPartialFill(10, 0));
        check("error body detected", isErrorResponse("{\"err_code_dcx\":\"x\"}") && isErrorResponse("") && isErrorResponse(null) && isErrorResponse("<html>"));
        check("normal body accepted", !isErrorResponse("{\"message\":\"success\"}"));

        System.out.println("\nSelf-test: " + (testsRun - testsFailed) + "/" + testsRun + " passed");
        return testsFailed == 0;
    }
}
