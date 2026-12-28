package com.algotrading.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Represents a single trade leg (entry + exit) in the strategy.
 * Multiple legs can occur due to reversals.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class TradeEntry {
    private int legNumber;           // 1st leg, 2nd leg (after reversal), etc.
    private OptionType optionType;   // CE or PE
    private String instrument;       // Option instrument key (e.g. NIFTY24APR22000CE)
    private int strikePrice;
    private ExpiryType expiryType;
    private int quantity;            // Number of lots * lot size

    private double entryPrice;       // Option price at entry
    private LocalDateTime entryTime;
    private double exitPrice;        // Option price at exit (0 if still open)
    private LocalDateTime exitTime;
    private String exitReason;       // TARGET, STOPLOSS, REVERSAL, MAX_REVERSALS, EOD

    private double pnl;              // (exitPrice - entryPrice) * quantity (for CE buy)
                                     // (entryPrice - exitPrice) * quantity (for PE buy)
    private boolean closed;

    // ── NIFTY Breakout V3 only (independent per-leg management) ──────────────
    // Persisted with the session so a restart neither resets nor loosens the recovery exit.
    private PositionStatus positionStatus;
    private double  recoveryReference;      // CTC = this leg's own entry premium (0 = never in recovery)
    private double  recoveryBestPremium;    // best premium since recovery activation
    private double  recoveryExitLevel;      // current recovery trailing exit premium
    private boolean trailingActive;         // profit trailing (after target), tracked per leg
    private double  trailingHighWatermark;

    // Exit in progress: the reason survives until the leg is fully closed, so a rejected or
    // partly filled exit is retried for the remaining quantity only.
    private String  pendingExitReason;
    private String  exitOrderTag;           // Kite tag of the outstanding exit order, if any
    private String  exitOrderId;
    private int     exitedQuantity;
    private double  exitedValue;            // sum of fill price × quantity
}
