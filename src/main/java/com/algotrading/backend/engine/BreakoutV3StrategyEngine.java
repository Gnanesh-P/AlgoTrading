package com.algotrading.backend.engine;

import com.algotrading.backend.cache.MarketDataCache;
import com.algotrading.backend.dto.AlgoStatusResponse;
import com.algotrading.backend.model.*;
import com.algotrading.backend.service.KiteInstrumentService;
import com.algotrading.backend.service.KiteTickerService;
import com.algotrading.backend.service.OptionInstrumentService;
import com.algotrading.backend.service.PremiumStrikeSelectionService;
import com.algotrading.backend.service.RiskExitEvaluator;
import com.algotrading.backend.service.SessionPersistenceService;
import com.algotrading.backend.service.TelegramService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import com.zerodhatech.models.Position;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.TaskScheduler;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * NIFTY Breakout V3 — Breakout V1 plus an optional recovery mode.
 *
 * Reference candles, breakout detection, strike selection and entries are inherited from V1; with
 * recoveryEnabled=false every override delegates to V1. With recovery on, CE and PE are managed
 * independently and can be open together:
 *
 *  - Target / SL / Trailing apply to each leg's own P&L.
 *  - At SL the leg is NOT exited; it enters RECOVERY_MODE with its entry premium as the CTC.
 *  - When premium reaches CTC + activationPoints, recovery trailing starts. The exit level is always
 *    1 point behind the best premium since activation (activation +1 → first exit level = CTC) and
 *    never loosens.
 *  - While a leg is in recovery, V1's breakout condition on the OTHER leg opens the reversal. Each
 *    side trades at most once per session: re-entry would otherwise fire on the very next tick, as
 *    the breakout condition is a level (premium above the reference), not a crossing.
 *  - Overall CTC: once one leg is booked in profit and the other is in recovery, exit the latter as
 *    soon as booked + open P&L is above zero.
 *  - Recovery square-off: at the configured time every open leg is closed, whatever its state, and
 *    the session stops — also when no entry has happened yet.
 *
 * All thresholds are evaluated intrabar on every tick, same as V1. SELL direction is mirrored.
 */
public class BreakoutV3StrategyEngine extends BreakoutStrategyEngine {

    private static final Logger log = LoggerFactory.getLogger(BreakoutV3StrategyEngine.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    /** Same moment as TradingEngineRegistry.squareOffAllEnginesEod(); no entries from here on. */
    public static final LocalTime EOD_CUTOFF = LocalTime.of(15, 14);
    private static final LocalTime MARKET_CLOSE = LocalTime.of(15, 30);

    private static final double RECOVERY_TRAIL_GAP = 1.0;
    private static final double EPS = 1e-6;
    private static final long EXIT_RETRY_MS = 5_000;
    private static final long SUBSCRIBE_RETRY_MS = 15_000;

    // Leg number → earliest time of the next exit attempt. Absent = no failed attempt so far.
    private final Map<Integer, Long> nextExitAttempt = new ConcurrentHashMap<>();
    private volatile long nextSubscribeCheck;

    public BreakoutV3StrategyEngine(TelegramService telegramService,
                                    PlatformUser platformUser,
                                    StrategyKey strategyKey,
                                    KiteConnect kiteConnect,
                                    MarketDataCache globalCache,
                                    OptionInstrumentService optionInstrumentService,
                                    KiteInstrumentService kiteInstrumentService,
                                    KiteTickerService kiteTickerService,
                                    PremiumStrikeSelectionService premiumStrikeSelectionService,
                                    TaskScheduler taskScheduler,
                                    SimpMessagingTemplate messagingTemplate,
                                    SessionPersistenceService sessionPersistence,
                                    RiskExitEvaluator riskExitEvaluator) {
        super(telegramService, platformUser, strategyKey, kiteConnect, globalCache, optionInstrumentService,
                kiteInstrumentService, kiteTickerService, premiumStrikeSelectionService, taskScheduler,
                messagingTemplate, sessionPersistence, riskExitEvaluator);
    }

    // ── Overridable for tests ──────────────────────────────────────────────────

    LocalTime nowIst() {
        return LocalTime.now(IST);
    }

    long fillTimeoutMs() {
        return 5_000;
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private boolean recoveryOn() {
        return session != null && session.getConfig() != null && session.getConfig().isRecoveryEnabled();
    }

    private boolean isSell() {
        return session.getConfig().getTradeDirection() == TradeDirection.SELL;
    }

    private List<TradeEntry> openLegs() {
        return session.getTradeLegs().stream().filter(l -> !l.isClosed()).toList();
    }

    /** Points in the leg's favour relative to its entry (mirrored for SELL). */
    private double favourablePoints(TradeEntry leg, double premium) {
        return isSell() ? leg.getEntryPrice() - premium : premium - leg.getEntryPrice();
    }

    /** Premium that lies the given favourable points away from the leg's entry. */
    private double premiumAt(TradeEntry leg, double points) {
        return isSell() ? leg.getEntryPrice() - points : leg.getEntryPrice() + points;
    }

    /** Whole-leg P&L at the given premium, including any part already exited. */
    private double legPnL(TradeEntry leg, double premium) {
        double exitValue = leg.getExitedValue() + premium * (leg.getQuantity() - leg.getExitedQuantity());
        double entryValue = leg.getEntryPrice() * leg.getQuantity();
        return isSell() ? entryValue - exitValue : exitValue - entryValue;
    }

    private double openPnL() {
        double pnl = 0;
        for (TradeEntry leg : openLegs()) {
            double ltp = getLtp(leg.getInstrument());
            if (ltp > 0) pnl += legPnL(leg, ltp);
        }
        return pnl;
    }

    private boolean recoverySquareOffDue() {
        TradingConfig cfg = session.getConfig();
        return cfg.isRecoverySquareOffEnabled() && cfg.getRecoverySquareOffTime() != null
                && !nowIst().isBefore(cfg.getRecoverySquareOffTime());
    }

    private String activationLabel() {
        return String.format("CTC %+.1f", session.getConfig().getRecoveryActivationPoints());
    }

    // ── Entries ────────────────────────────────────────────────────────────────

    @Override
    protected synchronized void checkBreakoutOnTick(String instrument, double price) {
        if (!recoveryOn()) {
            super.checkBreakoutOnTick(instrument, price);
            return;
        }
        if (session.getPendingStopReason() != null || !nowIst().isBefore(EOD_CUTOFF) || recoverySquareOffDue()) return;
        if (session.getState() == StrategyState.WAITING_FOR_CANDLES) {
            super.checkBreakoutOnTick(instrument, price); // first entry: unchanged V1 path
        } else if (session.getState() == StrategyState.IN_POSITION) {
            checkReversalEntry(instrument, price);
        }
    }

    private void checkReversalEntry(String instrument, double price) {
        TradingConfig cfg = session.getConfig();
        if (!cfg.isReversalEnabled() || session.isReversalBlocked()) return;
        if (cfg.getMaxReversals() >= 0 && session.getReversalCount() >= cfg.getMaxReversals()) return;

        OptionType side;
        if (instrument.equals(session.getLockedCeInstrument())) side = OptionType.CE;
        else if (instrument.equals(session.getLockedPeInstrument())) side = OptionType.PE;
        else return;

        if (session.getTradeLegs().stream().anyMatch(l -> l.getOptionType() == side)) return;
        if (openLegs().stream().noneMatch(l -> l.getPositionStatus().isInRecovery())) return;

        Candle ref = session.getLegReferenceCandles().get(side.name());
        if (ref == null) return;
        if (isSell() ? price >= ref.getLow() : price <= ref.getHigh()) return;

        log.info("[{}][BREAKOUT_V3] {} breakout @ {} while the other leg is in recovery → reversal entry", username(), side, price);
        int legsBefore = session.getTradeLegs().size();
        session.setReversalCount(session.getReversalCount() + 1);
        enterBreakout(side, "REVERSAL_" + session.getReversalCount());
        if (session.getTradeLegs().size() == legsBefore) {
            session.setReversalCount(session.getReversalCount() - 1);
        }
        persistAndBroadcast();
    }

    @Override
    protected void enterBreakout(OptionType leg, String reason) {
        super.enterBreakout(leg, reason);
        session.getTradeLegs().stream()
                .filter(l -> l.getPositionStatus() == null)
                .forEach(l -> l.setPositionStatus(PositionStatus.OPEN));
    }

    /**
     * V1 stops the session when an entry order fails. If that was a reversal entry the first leg is
     * still open, and stopping would abandon it — so only the reversal is given up.
     */
    @Override
    protected void internalStopSession(String reason) {
        if (recoveryOn() && !openLegs().isEmpty()) {
            session.setReversalBlocked(true);
            log.error("[{}][BREAKOUT_V3] Reversal abandoned, open leg stays managed: {}", username(), reason);
            sendTelegram("⚠️ <b>Reversal entry failed</b>\n" + reason + "\nThe open position is still being managed.");
            return;
        }
        super.internalStopSession(reason);
    }

    // ── Per-leg exits ──────────────────────────────────────────────────────────

    @Override
    synchronized void checkSLTargetOnTick(String instrument, double ltp) {
        if (!recoveryOn()) {
            super.checkSLTargetOnTick(instrument, ltp);
            return;
        }
        if (session.getState() != StrategyState.IN_POSITION) return;
        for (TradeEntry leg : openLegs()) {
            if (instrument.equals(leg.getInstrument())) evaluateLeg(leg, ltp);
        }
        afterLegChecks();
    }

    @Override
    protected void checkExitConditions() {
        if (!recoveryOn()) {
            super.checkExitConditions();
            return;
        }
        if (session.getState() != StrategyState.IN_POSITION) return;
        for (TradeEntry leg : openLegs()) {
            double ltp = getLtp(leg.getInstrument());
            if (ltp > 0) evaluateLeg(leg, ltp);
        }
        afterLegChecks();
    }

    private void evaluateLeg(TradeEntry leg, double ltp) {
        if (leg.getPendingExitReason() != null) {
            attemptExit(leg);
            return;
        }
        switch (leg.getPositionStatus()) {
            case OPEN -> evaluateOpenLeg(leg, ltp);
            case RECOVERY_MODE -> {
                double activation = session.getConfig().getRecoveryActivationPoints();
                if (favourablePoints(leg, ltp) >= activation - EPS) {
                    leg.setPositionStatus(PositionStatus.RECOVERY_TRAILING_ACTIVE);
                    raiseRecoveryExit(leg, ltp);
                }
            }
            case RECOVERY_TRAILING_ACTIVE -> {
                if (favourablePoints(leg, ltp) > favourablePoints(leg, leg.getRecoveryBestPremium()) + EPS) {
                    raiseRecoveryExit(leg, ltp);
                } else if (favourablePoints(leg, ltp) <= favourablePoints(leg, leg.getRecoveryExitLevel()) + EPS) {
                    requestExit(leg, "RECOVERY_EXIT", PositionStatus.RECOVERY_EXIT_TRIGGERED);
                }
            }
            default -> { }
        }
    }

    /** Same rules and order as RiskExitEvaluator, but on this leg's own P&L and trailing state. */
    private void evaluateOpenLeg(TradeEntry leg, double ltp) {
        TradingConfig cfg = session.getConfig();
        double pnl = legPnL(leg, ltp);

        if (cfg.getStopLoss() > 0 && pnl <= -cfg.getStopLoss()) {
            enterRecovery(leg, ltp, pnl);
            return;
        }
        if (cfg.getTrailingProfit() <= 0) {
            if (pnl >= cfg.getTargetProfit()) requestExit(leg, "TARGET", PositionStatus.TARGET_HIT);
            return;
        }
        if (!leg.isTrailingActive() && pnl >= cfg.getTargetProfit()) {
            leg.setTrailingActive(true);
            leg.setTrailingHighWatermark(pnl);
            persistAndBroadcast();
        }
        if (leg.isTrailingActive()) {
            if (pnl > leg.getTrailingHighWatermark()) leg.setTrailingHighWatermark(pnl);
            if (pnl <= leg.getTrailingHighWatermark() - cfg.getTrailingProfit()) {
                requestExit(leg, "TRAILING_STOP", PositionStatus.TARGET_HIT);
            }
        }
    }

    private void enterRecovery(TradeEntry leg, double ltp, double pnl) {
        leg.setRecoveryReference(leg.getEntryPrice());
        leg.setPositionStatus(PositionStatus.RECOVERY_MODE);
        double activation = premiumAt(leg, session.getConfig().getRecoveryActivationPoints());
        log.info("[{}][BREAKOUT_V3] {} SL hit @ {} (P&L {}) → RECOVERY_MODE, CTC={} activation={}",
                username(), leg.getOptionType(), ltp, pnl, leg.getEntryPrice(), activation);
        sendTelegram(String.format(
                "🛡️ <b>%s entered recovery mode</b>\nSL hit at <code>%.2f</code> — position held\nCTC: <code>%.2f</code>\nRecovery starts at: <code>%.2f</code>",
                leg.getOptionType(), ltp, leg.getEntryPrice(), activation));
        persistAndBroadcast();
    }

    private void raiseRecoveryExit(TradeEntry leg, double premium) {
        leg.setRecoveryBestPremium(premium);
        leg.setRecoveryExitLevel(isSell() ? premium + RECOVERY_TRAIL_GAP : premium - RECOVERY_TRAIL_GAP);
        log.info("[{}][BREAKOUT_V3] {} recovery best={} exit level={}",
                username(), leg.getOptionType(), premium, leg.getRecoveryExitLevel());
        persistAndBroadcast();
    }

    /** Session-level exits, then stop once flat. Runs after every per-leg evaluation. */
    private void afterLegChecks() {
        checkOverallCtc();
        checkRecoverySquareOff();
        stopIfFlat();
        updateOpenPnL();
    }

    private void checkOverallCtc() {
        if (!session.getConfig().isOverallCtcEnabled()) return;
        List<TradeEntry> open = openLegs();
        double booked = session.getTotalRealizedPnL();
        if (open.size() != 1 || booked <= 0 || !open.get(0).getPositionStatus().isInRecovery()) return;

        double ltp = getLtp(open.get(0).getInstrument());
        if (ltp <= 0) return;
        double total = booked + legPnL(open.get(0), ltp);
        if (total <= 0) return;
        log.info("[{}][BREAKOUT_V3] Overall CTC reached: booked={} total={}", username(), booked, total);
        requestExit(open.get(0), "OVERALL_CTC", PositionStatus.FORCE_EXIT_PENDING);
    }

    private void checkRecoverySquareOff() {
        if (session.getPendingStopReason() != null || !recoverySquareOffDue()) return;
        String reason = "Recovery square-off at " + session.getConfig().getRecoverySquareOffTime();
        if (session.getState() == StrategyState.WAITING_FOR_CANDLES) {
            if (strikeSelectionTask != null) {
                strikeSelectionTask.cancel(false);
                strikeSelectionTask = null;
            }
            super.internalStopSession(reason + " (no position taken)");
            persistAndBroadcast();
            return;
        }
        closeAll("RECOVERY_SQUARE_OFF", reason);
    }

    private void closeAll(String exitReason, String stopReason) {
        if (session.getPendingStopReason() == null) session.setPendingStopReason(stopReason);
        for (TradeEntry leg : openLegs()) {
            if (leg.getPendingExitReason() == null) {
                requestExit(leg, exitReason, PositionStatus.FORCE_EXIT_PENDING);
            } else {
                attemptExit(leg);
            }
        }
    }

    private void stopIfFlat() {
        if (session.getState() != StrategyState.IN_POSITION || !openLegs().isEmpty()) return;
        session.setOpenPnL(0);
        String reason = session.getPendingStopReason();
        if (reason == null) {
            TradeEntry last = session.getTradeLegs().stream()
                    .max(Comparator.comparing(TradeEntry::getExitTime)).orElseThrow();
            reason = last.getExitReason() + " hit: " + String.format("%.2f", session.getTotalRealizedPnL());
        }
        super.internalStopSession(reason);
        persistAndBroadcast();
    }

    // ── Exit orders ────────────────────────────────────────────────────────────

    private void requestExit(TradeEntry leg, String reason, PositionStatus pendingStatus) {
        leg.setPendingExitReason(reason);
        leg.setPositionStatus(pendingStatus);
        attemptExit(leg);
    }

    /**
     * Drives a leg with a pending exit towards closed. A live order is tagged and the tag is saved
     * before sending, so after a timeout, rejection, partial fill or restart the outstanding order is
     * looked up and settled first — a second order is only ever sent for quantity known to be unsold.
     */
    private void attemptExit(TradeEntry leg) {
        if (System.currentTimeMillis() < nextExitAttempt.getOrDefault(leg.getLegNumber(), 0L)) return;
        String problem;
        try {
            problem = session.getConfig().getTradeMode() == TradeMode.PAPER ? paperExit(leg) : liveExit(leg);
        } catch (Exception | KiteException e) {
            String msg = e instanceof KiteException ke ? ke.message : e.getMessage();
            problem = msg != null ? msg : e.getClass().getSimpleName();
        }

        if (leg.getExitedQuantity() >= leg.getQuantity()) {
            nextExitAttempt.remove(leg.getLegNumber());
            closeLeg(leg);
            return;
        }
        boolean firstFailure = nextExitAttempt.put(leg.getLegNumber(), System.currentTimeMillis() + EXIT_RETRY_MS) == null;
        log.error("[{}][BREAKOUT_V3] {} exit ({}) incomplete, {}/{} done — retrying: {}", username(),
                leg.getInstrument(), leg.getPendingExitReason(), leg.getExitedQuantity(), leg.getQuantity(), problem);
        if (firstFailure) {
            sendTelegram(String.format("🚨 <b>Exit not complete</b>\n%s — %d of %d qty closed\n%s\nRetrying every 5s. Please check Kite.",
                    leg.getInstrument(), leg.getExitedQuantity(), leg.getQuantity(), problem));
        }
        persistAndBroadcast();
    }

    private String paperExit(TradeEntry leg) {
        double ltp = getLtp(leg.getInstrument());
        if (ltp <= 0) return "No price available";
        bookFill(leg, leg.getQuantity() - leg.getExitedQuantity(), ltp);
        return null;
    }

    private String liveExit(TradeEntry leg) throws Exception, KiteException {
        if (kiteConnect == null) return "KiteConnect not initialized";

        if (leg.getExitOrderTag() != null) {
            if (leg.getExitOrderId() == null) leg.setExitOrderId(findOrderIdByTag(leg.getExitOrderTag()));
            if (leg.getExitOrderId() != null) {
                String problem = settleExitOrder(leg);
                if (leg.getExitOrderTag() != null || leg.getExitedQuantity() >= leg.getQuantity()) return problem;
            } else {
                leg.setExitOrderTag(null); // never reached Kite — safe to send again
            }
        }

        double ltp = getLtp(leg.getInstrument());
        if (!hasBrokerPosition(leg.getInstrument())) {
            log.warn("[{}][BREAKOUT_V3] No open position for {} at broker (manually squared off?)", username(), leg.getInstrument());
            bookFill(leg, leg.getQuantity() - leg.getExitedQuantity(), ltp);
            return null;
        }

        boolean buyBack = isSell();
        OrderParams p = new OrderParams();
        p.tradingsymbol = leg.getInstrument();
        p.exchange = session.getConfig().exchangeSegment();
        p.transactionType = buyBack ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        if (session.getConfig().getOrderType() == OrderType.MARKET) {
            p.orderType = Constants.ORDER_TYPE_MARKET;
            p.marketProtection = -1; // Kite rejects API MARKET orders sent with 0 (see BreakoutStrategyEngine)
        } else {
            p.orderType = Constants.ORDER_TYPE_LIMIT;
            p.price = roundToTick(ltp * (buyBack ? 1.02 : 0.98));
        }
        p.quantity = leg.getQuantity() - leg.getExitedQuantity();
        p.product = Constants.PRODUCT_MIS;
        p.validity = Constants.VALIDITY_DAY;
        p.tag = "V3" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        leg.setExitOrderTag(p.tag);
        leg.setExitOrderId(null);
        sessionPersistence.saveForUser(EngineKeys.of(username(), getStrategyKey()), session);

        leg.setExitOrderId(kiteConnect.placeOrder(p, Constants.VARIETY_REGULAR).orderId);
        return settleExitOrder(leg);
    }

    /** Waits for the exit order to finish; cancels what is unfilled, then books whatever did fill. */
    private String settleExitOrder(TradeEntry leg) throws Exception, KiteException {
        String orderId = leg.getExitOrderId();
        Order order = awaitFinal(orderId, fillTimeoutMs());
        if (!isFinal(order)) {
            try {
                kiteConnect.cancelOrder(orderId, Constants.VARIETY_REGULAR);
            } catch (Exception | KiteException e) {
                log.warn("[{}][BREAKOUT_V3] Cancel of {} failed (may just have filled): {}", username(), orderId, e.getMessage());
            }
            order = awaitFinal(orderId, 2_000);
            if (!isFinal(order)) return "Order " + orderId + " still pending at Kite";
        }

        int filled = parseQuantity(order.filledQuantity);
        if ("COMPLETE".equalsIgnoreCase(order.status) && filled == 0) filled = leg.getQuantity() - leg.getExitedQuantity();
        if (filled > 0) {
            double avg = order.averagePrice != null && !order.averagePrice.isBlank() ? Double.parseDouble(order.averagePrice) : 0;
            bookFill(leg, filled, avg > 0 ? avg : getLtp(leg.getInstrument()));
        }
        leg.setExitOrderTag(null);
        leg.setExitOrderId(null);
        return "Order " + orderId + " " + order.status + (order.statusMessage != null ? ": " + order.statusMessage : "");
    }

    private Order awaitFinal(String orderId, long timeoutMs) throws Exception, KiteException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            List<Order> history = kiteConnect.getOrderHistory(orderId);
            Order latest = history == null || history.isEmpty() ? null : history.get(history.size() - 1);
            if (isFinal(latest) || System.currentTimeMillis() >= deadline) return latest;
            Thread.sleep(200);
        }
    }

    private static boolean isFinal(Order o) {
        return o != null && ("COMPLETE".equalsIgnoreCase(o.status) || "REJECTED".equalsIgnoreCase(o.status)
                || "CANCELLED".equalsIgnoreCase(o.status));
    }

    private static int parseQuantity(String s) {
        return s == null || s.isBlank() ? 0 : (int) Double.parseDouble(s);
    }

    private String findOrderIdByTag(String tag) throws Exception, KiteException {
        List<Order> orders = kiteConnect.getOrders();
        if (orders == null) return null;
        return orders.stream().filter(o -> tag.equals(o.tag)).map(o -> o.orderId).findFirst().orElse(null);
    }

    /** Unlike V1's check, an API failure throws (→ retry) rather than counting as "already closed". */
    private boolean hasBrokerPosition(String instrument) throws Exception, KiteException {
        List<Position> net = kiteConnect.getPositions().get("net");
        if (net == null) throw new IllegalStateException("Kite returned no position list");
        return net.stream().anyMatch(p -> instrument.equalsIgnoreCase(p.tradingSymbol) && p.netQuantity != 0);
    }

    private void bookFill(TradeEntry leg, int quantity, double price) {
        leg.setExitedQuantity(leg.getExitedQuantity() + quantity);
        leg.setExitedValue(leg.getExitedValue() + quantity * price);
    }

    private void closeLeg(TradeEntry leg) {
        leg.setExitPrice(leg.getExitedValue() / leg.getExitedQuantity());
        leg.setExitTime(LocalDateTime.now(IST));
        leg.setExitReason(leg.getPendingExitReason());
        leg.setPnl(legPnL(leg, leg.getExitPrice()));
        leg.setPositionStatus(leg.getPositionStatus() == PositionStatus.FORCE_EXIT_PENDING
                ? PositionStatus.FORCE_CLOSED : PositionStatus.CLOSED);
        leg.setPendingExitReason(null);
        leg.setClosed(true);
        session.setCumulativePnL(session.getCumulativePnL() + leg.getPnl());

        log.info("[{}][BREAKOUT_V3] Exited {} exit={} legPnL={} cumPnL={} reason={}", username(),
                leg.getInstrument(), leg.getExitPrice(), leg.getPnl(), session.getCumulativePnL(), leg.getExitReason());
        sendTelegram(String.format(
                "🔚 <b>%s closed</b>\nEntry: <code>%.2f</code>  Exit: <code>%.2f</code>\nP/L: <code>%.2f</code>\nReason: <code>%s</code>\nStill open: <code>%d</code>",
                leg.getOptionType(), leg.getEntryPrice(), leg.getExitPrice(), leg.getPnl(), leg.getExitReason(), openLegs().size()));
        persistAndBroadcast();
    }

    // ── Timer / lifecycle ──────────────────────────────────────────────────────

    /** Time-based exits, exit retries and tick re-subscription must work even when no ticks arrive. */
    @Override
    public void onTimer() {
        ensureSubscribed();
        synchronized (this) {
            if (!recoveryOn()) return;
            if (session.getState() == StrategyState.WAITING_FOR_CANDLES) checkRecoverySquareOff();
            if (session.getState() != StrategyState.IN_POSITION) return;
            if (!nowIst().isBefore(MARKET_CLOSE)) return;
            if (session.getPendingStopReason() == null && session.getConfig().isSquareOffEod()
                    && !nowIst().isBefore(EOD_CUTOFF)) {
                squareOffEod(); // covers a restart that slept through the 15:14 cron
                return;
            }
            for (TradeEntry leg : openLegs()) {
                if (leg.getPendingExitReason() != null) attemptExit(leg);
            }
            afterLegChecks();
        }
    }

    /**
     * After a restart nothing re-subscribes a restored session's option tokens (the instrument cache
     * is not loaded that early), and stopping other algos can clear the shared subscriptions.
     */
    private void ensureSubscribed() {
        TradeSession s = session;
        long now = System.currentTimeMillis();
        if (s == null || !isActive() || now < nextSubscribeCheck) return;
        nextSubscribeCheck = now + SUBSCRIBE_RETRY_MS;

        Set<String> subscribed = kiteTickerService.getSubscribedInstruments();
        Map<Long, String> missing = new HashMap<>();
        for (String symbol : Arrays.asList(s.getLockedCeInstrument(), s.getLockedPeInstrument())) {
            if (symbol == null || subscribed.contains(symbol)) continue;
            kiteInstrumentService.findBySymbol(symbol).ifPresent(i -> missing.put(i.getInstrumentToken(), symbol));
        }
        if (missing.isEmpty()) return;
        log.warn("[{}][BREAKOUT_V3] Re-subscribing {}", username(), missing.values());
        subscribeInstruments(missing);
        kiteTickerService.subscribe(missing);
    }

    @Override
    public synchronized void restoreSession(TradeSession restored) {
        super.restoreSession(restored);
        // The reference candle is already known — without this the next candle to close would
        // be counted as "the 1st" and overwrite it.
        restored.getLegReferenceCandles().keySet().forEach(side -> legCandleCount.put(side, 1));
    }

    @Override
    public synchronized TradeSession stopSession() {
        if (!recoveryOn() || openLegs().isEmpty()) return super.stopSession();
        if (strikeSelectionTask != null) {
            strikeSelectionTask.cancel(false);
            strikeSelectionTask = null;
        }
        closeAll("MANUAL_STOP", "Manual stop");
        stopIfFlat();
        if (!openLegs().isEmpty()) {
            persistAndBroadcast();
            throw new IllegalStateException("Exit order not filled yet — retrying automatically. Please check Kite.");
        }
        sessionPersistence.clearForUser(EngineKeys.of(username(), getStrategyKey()));
        return session;
    }

    @Override
    public synchronized void squareOffEod() {
        if (!recoveryOn() || session.getState() != StrategyState.IN_POSITION || !session.getConfig().isSquareOffEod()) {
            super.squareOffEod();
            return;
        }
        closeAll("EOD", "End of day square-off at 15:14");
        stopIfFlat();
        if (openLegs().isEmpty()) {
            sessionPersistence.clearForUser(EngineKeys.of(username(), getStrategyKey()));
        }
        broadcastUpdate();
    }

    /**
     * Applies to legs that have not started recovery trailing yet. A leg already trailing keeps its
     * exit level, which must never loosen.
     */
    @Override
    public synchronized void updateRecoveryActivation(double points) {
        if (!recoveryOn()) throw new IllegalStateException("Recovery mode is not enabled for this session");
        session.getConfig().setRecoveryActivationPoints(points);
        log.info("[{}][BREAKOUT_V3] Recovery activation updated to {}", username(), activationLabel());
        persistAndBroadcast();
    }

    @Override
    protected void updateOpenPnL() {
        if (recoveryOn()) {
            session.setOpenPnL(openPnL());
        } else {
            super.updateOpenPnL();
        }
    }

    private String username() {
        return getUsername();
    }

    // ── Status ─────────────────────────────────────────────────────────────────

    @Override
    public synchronized AlgoStatusResponse buildStatusResponse() {
        AlgoStatusResponse resp = super.buildStatusResponse();
        if (resp == null || !recoveryOn()) return resp;

        TradingConfig cfg = session.getConfig();
        double open = openPnL();
        resp.setCurrentLegUnrealizedPnL(open);
        resp.setTotalPnL(session.getTotalRealizedPnL() + open);
        resp.setRecoveryEnabled(true);
        resp.setRecoveryActivationPoints(cfg.getRecoveryActivationPoints());
        resp.setRecoverySummary("Recovery: " + activationLabel()
                + (cfg.isOverallCtcEnabled() ? " · Overall CTC" : "")
                + (cfg.isRecoverySquareOffEnabled() ? " · Exit " + cfg.getRecoverySquareOffTime() : ""));
        openLegs().stream().filter(TradeEntry::isTrailingActive).findFirst().ifPresent(l -> {
            resp.setTrailingActive(true);
            resp.setTrailingHighWatermark(l.getTrailingHighWatermark());
        });
        resp.setOpenPositions(openLegs().stream().map(l -> {
            double ltp = getLtp(l.getInstrument());
            boolean recovery = l.getRecoveryReference() > 0;
            return AlgoStatusResponse.OpenPosition.builder()
                    .legNumber(l.getLegNumber())
                    .position(l.getOptionType().name())
                    .symbol(l.getInstrument())
                    .status(l.getPositionStatus().name())
                    .entryPrice(l.getEntryPrice())
                    .currentPrice(ltp)
                    .pnl(ltp > 0 ? legPnL(l, ltp) : 0)
                    .recoveryActivation(recovery ? premiumAt(l, cfg.getRecoveryActivationPoints()) : null)
                    .recoveryExitLevel(l.getRecoveryExitLevel() > 0 ? l.getRecoveryExitLevel() : null)
                    .build();
        }).toList());
        return resp;
    }
}
