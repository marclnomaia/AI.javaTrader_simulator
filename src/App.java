import java.util.*;
import java.time.*;

/**
 * Single-file Java runner for MA cross + risk rules.
 * - SELL when short SMA touches/crosses long SMA
 * - Auto-SELL on -9% drawdown from last buy
 * - After a sell, track the lowest price; notify at +2% rebound; auto-BUY at +5% rebound
 *
 * You can feed prices from anywhere (file, HTTP, etc.). For now, we use a demo array.
 */
public class App {

    // === Tunables ===
    static int SHORT = 20;   // short SMA window
    static int MED   = 50;   // medium SMA (not used in actions yet but computed for display/expansion)
    static int LONG  = 200;  // long SMA window

    static double STOP_LOSS_DROP = 0.09;  // 9%
    static double NOTIFY_REBOUND = 0.02;  // +2%
    static double REBUY_REBOUND  = 0.05;  // +5%

    // Trading state
    enum Position { FLAT, LONG_POS }
    static class State {
        Position pos = Position.FLAT;
        Double   lastBuyPrice = null;
        Double   lastSellPrice = null;

        // For re-entry logic after a sell
        boolean  waitingReentry = false;
        Double   postSellLow = null;
        boolean  notified2pct = false;
    }

    // ==== MAIN ====
    public static void main(String[] args) {
        System.out.println("Java bridge (single file) starting...");
        System.out.println("Rules: SELL on MA touch/cross, STOP -9%, re-buy on +5% from post-sell low (notify +2%).");

        // DEMO prices (replace with your own stream)
        // You can paste your own close prices here or wire to your Python service later.
        double[] closes = demoSeries();

        // Compute running SMAs & simulate
        runEngine(closes);

        System.out.println("\nDone.");
    }

    // Core engine – one pass over prices
    static void runEngine(double[] closes) {
        State st = new State();
        Deque<Double> wShort = new ArrayDeque<>();
        Deque<Double> wMed   = new ArrayDeque<>();
        Deque<Double> wLong  = new ArrayDeque<>();
        double sumS = 0, sumM = 0, sumL = 0;

        Double prevShort = null, prevLong = null;

        for (int i = 0; i < closes.length; i++) {
            double px = closes[i];
            LocalDate d = LocalDate.of(2020,1,1).plusDays(i); // fake dates for demo output

            // update windows
            sumS += px; wShort.addLast(px); if (wShort.size() > SHORT) sumS -= wShort.removeFirst();
            sumM += px; wMed.addLast(px);   if (wMed.size()   > MED)   sumM -= wMed.removeFirst();
            sumL += px; wLong.addLast(px);  if (wLong.size()  > LONG)  sumL -= wLong.removeFirst();

            Double sSMA = (wShort.size() == SHORT) ? (sumS / SHORT) : null;
            Double mSMA = (wMed.size()   == MED)   ? (sumM / MED)   : null; // presently informational
            Double lSMA = (wLong.size()  == LONG)  ? (sumL / LONG)  : null;

            // Re-entry tracking after a sell
            if (st.waitingReentry) {
                if (st.postSellLow == null || px < st.postSellLow) {
                    st.postSellLow = px;
                }
                // notify at +2% from the low (once)
                if (!st.notified2pct && st.postSellLow != null && px >= st.postSellLow * (1.0 + NOTIFY_REBOUND)) {
                    notifyMsg(d, px, "REBOUND +2% alert (consider re-entry soon)");
                    st.notified2pct = true;
                }
                // auto buy at +5% from the low
                if (st.postSellLow != null && px >= st.postSellLow * (1.0 + REBUY_REBOUND)) {
                    buy(d, st, px, "Auto BUY: +5% from post-sell low");
                    // reset reentry flags
                    st.waitingReentry = false;
                    st.postSellLow = null;
                    st.notified2pct = false;
                }
            }

            // Stop-loss while in position
            if (st.pos == Position.LONG_POS && st.lastBuyPrice != null) {
                if (px <= st.lastBuyPrice * (1.0 - STOP_LOSS_DROP)) {
                    sell(d, st, px, "STOP-LOSS -9%");
                    // enable re-entry tracking
                    st.waitingReentry = true;
                    st.postSellLow = px;
                    st.notified2pct = false;
                    // continue; avoid double-actions same bar
                    continue;
                }
            }

            // MA cross/touch SELL rule
            if (sSMA != null && lSMA != null) {
                if (prevShort != null && prevLong != null) {
                    boolean crossedOrTouched =
                            (prevShort <= prevLong && sSMA >= lSMA) ||
                                    (prevShort >= prevLong && sSMA <= lSMA) ||
                                    (Math.abs(sSMA - lSMA) < 1e-9);

                    if (crossedOrTouched) {
                        notifyMsg(d, px, String.format(
                                "MA TOUCH/CROSS: short=%.2f long=%.2f (action=SELL)", sSMA, lSMA));
                        if (st.pos == Position.LONG_POS) {
                            sell(d, st, px, "MA touch/cross");
                            // start re-entry tracking after any sell
                            st.waitingReentry = true;
                            st.postSellLow = px;
                            st.notified2pct = false;
                        }
                    }
                }
                prevShort = sSMA; prevLong = lSMA;
            }

            // (Optional) entry if flat and uptrend resumes: short rises above long
            if (st.pos == Position.FLAT && sSMA != null && lSMA != null && sSMA > lSMA) {
                buy(d, st, px, "Trend entry: short>long");
            }

            // You can print running info if you like:
            // if (sSMA!=null && lSMA!=null) System.out.printf("%s px=%.2f s=%.2f m=%s l=%.2f%n",
            //         d, px, sSMA, mSMA==null?"-":String.format("%.2f",mSMA), lSMA);
        }
    }

    // === helpers ===

    static void buy(LocalDate d, State st, double px, String reason) {
        if (st.pos == Position.LONG_POS) return;
        st.pos = Position.LONG_POS;
        st.lastBuyPrice = px;
        System.out.printf("%s BUY @ %.2f  -- %s%n", d, px, reason);
    }

    static void sell(LocalDate d, State st, double px, String reason) {
        if (st.pos == Position.FLAT) return;
        st.pos = Position.FLAT;
        st.lastSellPrice = px;
        double pnlPct = (st.lastBuyPrice != null) ? (px / st.lastBuyPrice - 1.0) * 100.0 : 0.0;
        System.out.printf("%s SELL @ %.2f  (PnL %.2f%%) -- %s%n", d, px, pnlPct, reason);
        st.lastBuyPrice = null;
    }

    static void notifyMsg(LocalDate d, double px, String msg) {
        System.out.printf("%s [NOTICE] px=%.2f :: %s%n", d, px, msg);
        // TODO: route to email/telegram/desktop if desired
        java.awt.Toolkit.getDefaultToolkit().beep(); // simple audible signal (may be muted on some systems)
    }

    // Demo series to show behavior (replace with your own prices)
    static double[] demoSeries() {
        // 240 bars ~ 1 year of trading days; values roughly oscillate then trend down/up to trigger rules
        Random r = new Random(42);
        double[] arr = new double[260];
        double p = 100;
        for (int i = 0; i < arr.length; i++) {
            // slow drift + some noise
            double drift = (i < 100 ? 0.02 : (i < 160 ? -0.05 : 0.06)) / 252.0;
            p *= (1.0 + drift + (r.nextGaussian()*0.004));
            arr[i] = Math.max(1.0, p);
        }
        return arr;
    }
}
