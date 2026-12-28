// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.engine;

public final class HistoryAllowance {

    public static final long FLOOR = 64L << 20;
    public static final int LIVE_FRACTION = 2;

    private HistoryAllowance() {
    }

    public static long resolve(long configured, long liveBytes) {
        return configured == EngineOptions.AUTOMATIC_HISTORY ? Math.max(FLOOR, liveBytes / LIVE_FRACTION) : configured;
    }
}
