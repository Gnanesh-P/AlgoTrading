package com.algotrading.backend.model;

/** Lifecycle of one leg in NIFTY Breakout V3, where CE and PE are managed independently. Null for other strategies. */
public enum PositionStatus {
    OPEN,
    TARGET_HIT,                 // target/trailing-profit exit order pending
    RECOVERY_MODE,              // SL was hit; waiting for the recovery activation price
    RECOVERY_TRAILING_ACTIVE,   // activation price reached; exit level ratchets with each new best premium
    RECOVERY_EXIT_TRIGGERED,    // recovery exit order pending
    FORCE_EXIT_PENDING,         // square-off / manual / overall-CTC exit order pending
    CLOSED,
    FORCE_CLOSED;

    public boolean isInRecovery() {
        return this == RECOVERY_MODE || this == RECOVERY_TRAILING_ACTIVE;
    }
}
