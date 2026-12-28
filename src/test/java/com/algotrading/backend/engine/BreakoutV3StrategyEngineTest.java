package com.algotrading.backend.engine;

import com.algotrading.backend.cache.MarketDataCache;
import com.algotrading.backend.model.*;
import com.algotrading.backend.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import com.zerodhatech.models.OrderResponse;
import com.zerodhatech.models.Position;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.TaskScheduler;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Qty is 65 (1 lot): target 1300 = +20 points, SL 1300 = -20 points. Reference high is 199 for both legs. */
class BreakoutV3StrategyEngineTest {

    private static final String CE = "NIFTYCE", PE = "NIFTYPE";

    private final KiteConnect kite = mock(KiteConnect.class);
    private final KiteTickerService ticker = mock(KiteTickerService.class);
    private final KiteInstrumentService instruments = mock(KiteInstrumentService.class);
    private LocalTime now = LocalTime.of(10, 0);
    private TradingConfig cfg;
    private BreakoutV3StrategyEngine engine;

    @BeforeEach
    void setUp() {
        cfg = TradingConfig.builder()
                .strategyKey(StrategyKey.NIFTY_BREAKOUT_V3).tradeDirection(TradeDirection.BUY)
                .tradeMode(TradeMode.PAPER).strikeMode(StrikeMode.MANUAL).startCandleTime(LocalTime.of(9, 20))
                .lotQuantity(1).targetProfit(1300).stopLoss(1300).maxReversals(1).reversalEnabled(true)
                .squareOffEod(true).recoveryEnabled(true).recoveryActivationPoints(1)
                .recoverySquareOffEnabled(true).recoverySquareOffTime(LocalTime.NOON)
                .build();
        engine = newEngine(newSession());
    }

    private TradeSession newSession() {
        TradeSession s = TradeSession.builder().sessionId("s").tradeDate(LocalDate.now()).config(cfg)
                .state(StrategyState.WAITING_FOR_CANDLES).lockedCeInstrument(CE).lockedPeInstrument(PE).build();
        s.getLegReferenceCandles().put("CE", Candle.builder().high(199).low(150).build());
        s.getLegReferenceCandles().put("PE", Candle.builder().high(199).low(150).build());
        return s;
    }

    private BreakoutV3StrategyEngine newEngine(TradeSession s) {
        BreakoutV3StrategyEngine e = new BreakoutV3StrategyEngine(mock(TelegramService.class),
                PlatformUser.builder().username("u").role("TRADER").build(), StrategyKey.NIFTY_BREAKOUT_V3, kite,
                mock(MarketDataCache.class), mock(OptionInstrumentService.class), instruments, ticker,
                mock(PremiumStrikeSelectionService.class), mock(TaskScheduler.class), mock(SimpMessagingTemplate.class),
                mock(SessionPersistenceService.class), new RiskExitEvaluator()) {
            @Override LocalTime nowIst() { return now; }
            @Override long fillTimeoutMs() { return 0; }
        };
        e.restoreSession(s);
        return e;
    }

    private void tick(String instrument, double... prices) {
        for (double p : prices) engine.processTick(MarketTick.builder().instrument(instrument).lastPrice(p).build());
    }

    private TradeEntry leg(int i) { return engine.getSession().getTradeLegs().get(i); }
    private int legs() { return engine.getSession().getTradeLegs().size(); }
    private boolean stopped() { return engine.getSession().getState() == StrategyState.STOPPED; }

    /** PE in at 200 and in recovery; CE in at 200 and still open. */
    private void bothOpen() {
        tick(PE, 200, 180);
        tick(CE, 200);
        assertEquals(2, legs());
    }

    @Test
    void targetWithoutRecovery() {
        tick(PE, 200, 220);
        assertTrue(stopped());
        assertEquals("TARGET", leg(0).getExitReason());
        assertEquals(1300, leg(0).getPnl(), 0.01);
    }

    @Test
    void slEntersRecoveryThenActivatesRatchetsAndExits() {
        tick(PE, 200, 180);
        assertEquals(PositionStatus.RECOVERY_MODE, leg(0).getPositionStatus());
        assertEquals(200, leg(0).getRecoveryReference());
        tick(PE, 200.95);
        assertEquals(PositionStatus.RECOVERY_MODE, leg(0).getPositionStatus());
        tick(PE, 201);
        assertEquals(PositionStatus.RECOVERY_TRAILING_ACTIVE, leg(0).getPositionStatus());
        assertEquals(200, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 202);
        assertEquals(201, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 203);
        assertEquals(202, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 205);
        assertEquals(204, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 204.5);
        assertEquals(204, leg(0).getRecoveryExitLevel(), 0.001);
        assertFalse(leg(0).isClosed());
        tick(PE, 204);
        assertEquals("RECOVERY_EXIT", leg(0).getExitReason());
        assertTrue(stopped());
    }

    @Test
    void negativeActivationExitsBelowCost() {
        cfg.setRecoveryActivationPoints(-5);
        tick(PE, 200, 180, 195);
        assertEquals(194, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 194);
        assertEquals(-390, leg(0).getPnl(), 0.01);
    }

    @Test
    void sellDirectionIsMirrored() {
        cfg.setTradeDirection(TradeDirection.SELL);
        tick(PE, 149, 169);
        assertEquals(PositionStatus.RECOVERY_MODE, leg(0).getPositionStatus());
        tick(PE, 148);
        assertEquals(149, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 146);
        assertEquals(147, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 147);
        assertEquals(130, leg(0).getPnl(), 0.01);
    }

    @Test
    void oppositeBreakoutWaitsUntilFirstLegIsInRecovery() {
        tick(PE, 200);
        tick(CE, 205);
        assertEquals(1, legs());
        tick(PE, 180);
        tick(CE, 206);
        assertEquals(2, legs());
        assertFalse(leg(0).isClosed());
        assertEquals(1, engine.getSession().getReversalCount());
    }

    @Test
    void reversalTargetLeavesFirstLegOpenAndDoesNotReenter() {
        bothOpen();
        tick(CE, 220, 221, 230);
        assertTrue(leg(1).isClosed());
        assertFalse(leg(0).isClosed());
        assertEquals(2, legs());
        assertFalse(stopped());
        tick(PE, 201, 200);
        assertTrue(leg(0).isClosed());
        assertTrue(stopped());
    }

    @Test
    void firstLegRecoversWhileReversalStaysOpen() {
        bothOpen();
        tick(PE, 201, 200);
        assertTrue(leg(0).isClosed());
        assertFalse(leg(1).isClosed());
        assertFalse(stopped());
    }

    @Test
    void bothRecoverIndependently() {
        bothOpen();
        tick(CE, 180);
        assertEquals(PositionStatus.RECOVERY_MODE, leg(1).getPositionStatus());
        tick(CE, 203);
        assertEquals(202, leg(1).getRecoveryExitLevel(), 0.001);
        assertEquals(0, leg(0).getRecoveryExitLevel());
        tick(CE, 202);
        assertTrue(leg(1).isClosed());
        assertFalse(leg(0).isClosed());
    }

    @Test
    void overallCtcExitsRemainingLegOnlyWhenTotalIsPositive() {
        cfg.setOverallCtcEnabled(true);
        tick(PE, 200, 170);
        tick(CE, 200, 220); // +1300 booked, PE at -1950
        assertFalse(leg(0).isClosed());
        tick(PE, 180);      // exactly zero overall
        assertFalse(leg(0).isClosed());
        tick(PE, 180.05);
        assertEquals("OVERALL_CTC", leg(0).getExitReason());
        assertTrue(stopped());
        assertTrue(engine.getSession().getTotalRealizedPnL() > 0);
    }

    @Test
    void overallCtcOffKeepsRemainingLeg() {
        bothOpen();
        tick(CE, 220);
        tick(PE, 190);
        assertFalse(leg(0).isClosed());
    }

    private void squareOffAtTwo() {
        cfg.setRecoverySquareOffTime(LocalTime.of(14, 0));
        now = LocalTime.of(13, 59, 59);
        engine.onTimer();
        assertFalse(stopped());
        now = LocalTime.of(14, 0);
        engine.onTimer(); // no tick needed
        assertTrue(stopped());
        assertTrue(engine.getSession().getTradeLegs().stream().allMatch(TradeEntry::isClosed));
    }

    @Test
    void squareOffTimeClosesOpenLegNotInRecovery() {
        tick(PE, 200, 205);
        squareOffAtTwo();
        assertEquals("RECOVERY_SQUARE_OFF", leg(0).getExitReason());
        assertEquals(PositionStatus.FORCE_CLOSED, leg(0).getPositionStatus());
    }

    @Test
    void squareOffTimeClosesOneRecoveryAndOneOpenLeg() {
        bothOpen();
        squareOffAtTwo();
    }

    @Test
    void squareOffTimeClosesBothLegsInRecovery() {
        bothOpen();
        tick(CE, 180);
        squareOffAtTwo();
    }

    @Test
    void squareOffTimeClosesRemainingLegAndKeepsBookedLeg() {
        bothOpen();
        tick(CE, 220);
        squareOffAtTwo();
        assertEquals("TARGET", leg(1).getExitReason());
    }

    @Test
    void squareOffTimeStopsBeforeAnyEntry() {
        squareOffAtTwo();
        tick(PE, 200);
        assertEquals(0, legs());
    }

    @Test
    void noEntryOnATickAtSquareOffTime() {
        now = LocalTime.NOON; // tick arrives before the timer runs
        tick(PE, 200);
        assertEquals(0, legs());
    }

    @Test
    void squareOffTimeIgnoredWhenUnticked() {
        cfg.setRecoverySquareOffEnabled(false);
        tick(PE, 200);
        now = LocalTime.of(14, 0);
        engine.onTimer();
        assertFalse(leg(0).isClosed());
    }

    @Test
    void liveActivationChangeAppliesToWaitingLeg() {
        tick(PE, 200, 180);
        engine.updateRecoveryActivation(3);
        tick(PE, 202);
        assertEquals(PositionStatus.RECOVERY_MODE, leg(0).getPositionStatus());
        tick(PE, 203);
        assertEquals(202, leg(0).getRecoveryExitLevel(), 0.001);
    }

    @Test
    void liveActivationChangeDoesNotLoosenActiveTrailing() {
        tick(PE, 200, 180, 204);
        engine.updateRecoveryActivation(-5);
        assertEquals(203, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 203);
        assertTrue(leg(0).isClosed());
    }

    @Test
    void eodClosesBothAndBlocksNewEntries() {
        bothOpen();
        now = LocalTime.of(15, 14);
        engine.squareOffEod();
        assertTrue(leg(0).isClosed() && leg(1).isClosed() && stopped());

        engine = newEngine(newSession());
        tick(PE, 200);
        assertEquals(0, legs());
    }

    @Test
    void manualStopClosesBoth() {
        bothOpen();
        engine.stopSession();
        assertTrue(leg(0).isClosed() && leg(1).isClosed() && stopped());
    }

    @Test
    void recoveryDisabledBehavesLikeV1() {
        cfg.setRecoveryEnabled(false);
        tick(PE, 200);
        tick(CE, 200);
        assertTrue(leg(0).isClosed());
        assertEquals("REVERSAL", leg(0).getExitReason());
        tick(CE, 180);
        assertEquals("STOPLOSS", leg(1).getExitReason());
        assertTrue(stopped());
    }

    @Test
    void restartKeepsRecoveryStateAndResubscribes() throws Exception {
        tick(PE, 200, 180, 205);
        ObjectMapper m = new ObjectMapper().registerModule(new JavaTimeModule());
        TradeSession reloaded = m.readValue(m.writeValueAsString(engine.getSession()), TradeSession.class);
        when(instruments.findBySymbol(anyString())).thenAnswer(i -> Optional.of(
                KiteInstrument.builder().instrumentToken(CE.equals(i.getArgument(0)) ? 1 : 2).tradingsymbol(i.getArgument(0)).build()));

        engine = newEngine(reloaded);
        engine.onTimer();
        verify(ticker).subscribe(Map.of(1L, CE, 2L, PE));
        assertEquals(204, leg(0).getRecoveryExitLevel(), 0.001);
        tick(PE, 204);
        assertTrue(leg(0).isClosed());
    }

    // ── LIVE exit orders ───────────────────────────────────────────────────────

    private static Order order(String status, String filled, String avg) {
        Order o = new Order();
        o.status = status;
        o.filledQuantity = filled;
        o.averagePrice = avg;
        return o;
    }

    private void live() throws Exception, KiteException {
        tick(PE, 200, 180, 201);
        cfg.setTradeMode(TradeMode.LIVE);
        Position p = new Position();
        p.tradingSymbol = PE;
        p.netQuantity = 65;
        when(kite.getPositions()).thenReturn(Map.of("net", List.of(p)));
        OrderResponse r = new OrderResponse();
        r.orderId = "1";
        when(kite.placeOrder(any(), any())).thenReturn(r);
    }

    private void retryNow() throws Exception {
        var f = BreakoutV3StrategyEngine.class.getDeclaredField("nextExitAttempt");
        f.setAccessible(true);
        ((Map<?, Long>) f.get(engine)).replaceAll((k, v) -> 0L);
        engine.onTimer();
    }

    @Test
    void rejectedExitKeepsLegOpenAndRetriesOnTimer() throws Exception, KiteException {
        live();
        when(kite.getOrderHistory("1")).thenReturn(List.of(order("REJECTED", "0", "0")));
        tick(PE, 200, 199, 198);
        assertFalse(leg(0).isClosed());
        verify(kite, times(1)).placeOrder(any(), any()); // not re-sent on every tick

        when(kite.getOrderHistory("1")).thenReturn(List.of(order("COMPLETE", "65", "198")));
        retryNow();
        assertTrue(leg(0).isClosed());
        assertEquals(198, leg(0).getExitPrice(), 0.001);
        assertTrue(stopped());
    }

    @Test
    void partialFillRetriesOnlyTheRemainder() throws Exception, KiteException {
        live();
        List<Integer> quantities = new ArrayList<>();
        OrderResponse r = new OrderResponse();
        r.orderId = "1";
        when(kite.placeOrder(any(), any())).thenAnswer(i -> {
            quantities.add(((OrderParams) i.getArgument(0)).quantity);
            return r;
        });
        when(kite.getOrderHistory("1")).thenReturn(List.of(order("OPEN", "25", "200")), List.of(order("CANCELLED", "25", "200")),
                List.of(order("COMPLETE", "40", "190")));
        tick(PE, 200);
        verify(kite).cancelOrder("1", "regular");
        assertFalse(leg(0).isClosed());
        retryNow();
        assertEquals(List.of(65, 40), quantities);
        assertTrue(leg(0).isClosed());
        assertEquals((25 * 200 + 40 * 190) / 65.0, leg(0).getExitPrice(), 0.001);
    }

    @Test
    void timeoutWhilePlacingDoesNotSendASecondOrder() throws Exception, KiteException {
        live();
        when(kite.placeOrder(any(), any())).thenThrow(new java.net.SocketTimeoutException("timeout"));
        tick(PE, 200);
        assertFalse(leg(0).isClosed());

        Order placed = order("COMPLETE", "65", "199.5");
        placed.orderId = "9";
        placed.tag = leg(0).getExitOrderTag();
        when(kite.getOrders()).thenReturn(List.of(placed));
        when(kite.getOrderHistory("9")).thenReturn(List.of(placed));
        retryNow();
        assertTrue(leg(0).isClosed());
        verify(kite, times(1)).placeOrder(any(), any());
    }

    @Test
    void failedReversalEntryKeepsFirstLegManaged() throws Exception, KiteException {
        tick(PE, 200, 180);
        cfg.setTradeMode(TradeMode.LIVE);
        when(kite.placeOrder(any(), any())).thenThrow(new IllegalStateException("margin"));
        tick(CE, 200, 201, 202);
        assertFalse(stopped());
        assertEquals(1, legs());
        assertEquals(0, engine.getSession().getReversalCount());
        assertTrue(engine.getSession().isReversalBlocked());
    }
}
