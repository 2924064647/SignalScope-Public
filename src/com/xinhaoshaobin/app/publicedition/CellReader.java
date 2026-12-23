package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrengthGsm;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthWcdma;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.telephony.ServiceState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Reads per-SIM cell information through the public TelephonyManager API. */
final class CellReader {

    static final int NA = Integer.MIN_VALUE;

    private CellReader() {
    }

    static final class Neighbor {
        String tech = "";
        String band = "";
        int arfcn = NA;
        int pci = NA;
        int rsrp = NA;
        int rsrq = NA;
        int sinr = NA;
        long cellId = -1;
    }

    static final class Slot {
        int slotIndex;
        int subId = -1;
        boolean defaultData;
        boolean cellsFromDefaultTm;
        boolean present;
        String simOperator = "";
        String operator = "";
        String mcc = "";
        String mnc = "";
        /** PLMN stored on the SIM itself (differs from the registered PLMN when roaming). */
        String simMcc = "";
        String simMnc = "";
        String netType = "";
        int netTypeInt;
        boolean roaming;
        String simState = "";
        boolean hasCell;
        String tech = "";
        int arfcn = NA;
        String band = "";
        double dlFreq;
        int pci = NA;
        long cellId = -1L;
        int tac = NA;
        int bandwidthKhz = NA;
        int rsrp = NA;
        int rsrq = NA;
        int sinr = NA;
        int rssi = NA;
        int level = NA;
        int ta = NA;
        boolean tdd;
        boolean duplexKnown = true;
        boolean plmnMismatch;
        boolean signalOnly;
        boolean sharedCell;
        boolean inferred;
        boolean subSignal;
        boolean perSubCells;
        String cellType = "";
        final List<Neighbor> neighbors = new ArrayList<>();
        /** NSA/SA label derived ONLY from ServiceState + the NR fields in SignalStrength. */
        String networkMode = "";
        /** Signal fields after the collector's smoothing. raw* keeps the unmodified sample. */
        int rawRsrp = NA, rawRsrq = NA, rawSinr = NA, rawRssi = NA;
        // UI-only: per-subscription LTE RSSNR may update much less often than CellInfo.
        int reportedLteSinr = NA;
        long reportedLteSinrMs = -1L;
        int rawLteRsrp = NA, rawLteRsrq = NA, rawLteSinr = NA, rawLteRssi = NA;
        int rawNrRsrp = NA, rawNrRsrq = NA, rawNrSinr = NA;
        String signalSource = "";
        long signalTime = 0L;
        /** Time of the primary RSRP sample, in SystemClock.elapsedRealtime() milliseconds. */
        long measurementElapsedRealtimeMs = -1L;
        boolean noService;
        /** Time of the CellInfo used for identity; independent of a signal-only update. */
        long cellIdentityElapsedRealtimeMs = -1L;
        boolean stale = false;
        long dataAgeMs = 0L;
    }

    private static boolean granted(Context c, String p) {
        return c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    static List<Slot> read(Context ctx) {
        return read(ctx, false);
    }

    /** Status of the optional per-subscription cell query, shown in the UI/diagnostics. */
    static volatile String perSubStatus = "\u672a\u5c1d\u8bd5";
    /** True once requestCellInfoUpdate() actually returned a per-SIM cell list. */
    static volatile boolean perSubWorked;

    /**
     * @param perSubQuery when true, try to obtain each SIM's OWN cell list via
     *                    {@code requestCellInfoUpdate} (API 29+) and, if that fails, the
     *                    hidden {@code getAllCellInfo(int subId)} through reflection.
     *                    Must be called off the UI thread (it waits up to ~1.2 s).
     */
    static List<Slot> read(Context ctx, boolean perSubQuery) {
        return readInternal(ctx, perSubQuery, -1, null, null, null);
    }

    /**
     * Reads just one subscription. The collector gives every SIM its own worker so the two
     * slots never query each other's TelephonyManager.
     */
    static Slot readSlot(Context ctx, int slotIndex, int subId, boolean perSubQuery,
                         Slot previous) {
        List<Slot> one = readInternal(ctx, perSubQuery, slotIndex, subId, null, previous);
        for (Slot s : one) {
            if (s.slotIndex == slotIndex) return s;
        }
        return null;
    }

    /**
     * Event-11 sample: use the subscription's own list delivered by CellInfoListener.
     * Never call requestCellInfoUpdate from that callback (it can trigger event 11 again).
     */
    static Slot readSlotFromCells(Context ctx, int slotIndex, int subId,
                                  List<CellInfo> callbackCells, Slot previous) {
        List<Slot> one = readInternal(ctx, false, slotIndex, subId, callbackCells, previous);
        for (Slot s : one) {
            if (s.slotIndex == slotIndex) return s;
        }
        return null;
    }

    private static List<Slot> readInternal(Context ctx, boolean perSubQuery, int onlySlot,
                                           Integer expectedSubId, List<CellInfo> callbackCells,
                                           Slot previous) {
        List<Slot> out = new ArrayList<>();
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) {
            return out;
        }
        List<SubscriptionInfo> subs = queryActiveSubs(ctx);
        if (subs == null) {
            if (expectedSubId != null) return out;
            subs = Collections.emptyList();
        }
        if (subs.isEmpty()) {
            if (expectedSubId != null && expectedSubId != -1) return out;
            Slot s = new Slot();
            s.slotIndex = 0;
            s.present = defaultSimPresent(tm);
            fillBasics(ctx, s, tm);
            if (s.present && !s.noService) {
                List<CellInfo> cells = callbackCells != null && !callbackCells.isEmpty()
                        ? callbackCells : safeGetAll(tm);
                fillCells(s, cells, readSubSignal(tm), previous);
                s.perSubCells = cells == callbackCells;
            }
            if (onlySlot < 0 || onlySlot == 0) out.add(s);
            return out;
        }
        List<SubscriptionInfo> sorted = new ArrayList<>(subs);
        Collections.sort(sorted, (a, b) ->
                Integer.compare(a.getSimSlotIndex(), b.getSimSlotIndex()));
        // SIM replacement keeps the physical slot but changes the subscription id. Drop
        // old ids first; otherwise a persistent "old subId -> slot 0" mapping makes
        // SlotMap.decide() reject the new subId forever (observed on Huawei Android 10).
        List<Integer> activeSubIds = new ArrayList<>(sorted.size());
        for (SubscriptionInfo si : sorted) {
            activeSubIds.add(si.getSubscriptionId());
        }
        if (expectedSubId == null) SlotMap.retainActive(ctx, activeSubIds);
        int defaultDataSub = defaultDataSubId();
        int activeCount = sorted.size();
        int phoneCount = phoneCount(tm);

        for (SubscriptionInfo si : sorted) {
            int subId = si.getSubscriptionId();
            // getSimSlotIndex() is transiently -1 while the subscription DB refreshes;
            // guessing here is what made the SIM pages flash each other's data.
            int idx = expectedSubId == null
                    ? SlotMap.resolve(ctx, subId, si.getSimSlotIndex(), activeCount, phoneCount)
                    : SlotMap.slotOf(ctx, subId);
            if (idx < 0) {
                continue;
            }
            if (onlySlot >= 0 && idx != onlySlot) continue;
            if (expectedSubId != null && subId != expectedSubId) continue;
            Slot s = new Slot();
            s.slotIndex = idx;
            s.subId = subId;
            s.defaultData = s.subId == defaultDataSub;
            s.present = true;
            String carrierName = nz(si.getCarrierName() == null ? "" : si.getCarrierName().toString());
            s.simOperator = carrierName;
            try {
                if (si.getMcc() > 0) {
                    s.simMcc = String.valueOf(si.getMcc());
                }
                if (si.getMnc() >= 0) {
                    s.simMnc = si.getMnc() < 10 ? "0" + si.getMnc() : String.valueOf(si.getMnc());
                }
            } catch (Exception ignored) {
            }
            TelephonyManager sub = null;
            try {
                sub = tm.createForSubscriptionId(si.getSubscriptionId());
            } catch (Exception ignored) {
            }
            TelephonyManager t = sub == null ? tm : sub;
            if (sub == null && !s.defaultData) {
                // The default TelephonyManager describes the default card, not this
                // non-default subscription. Never copy its operator/netType/PLMN/roaming/
                // SIM state into this slot: that could show card 1's values, or even mark
                // the whole slot empty because the default card is out of service. The
                // SubscriptionInfo fields above (carrier name/PLMN) are all we can trust.
                out.add(s);
                continue;
            }
            fillBasics(ctx, s, t);
            if (sub == null) {
                // fillBasics() ran on the default manager; keep SubscriptionInfo's carrier
                // name rather than overwriting it with the other card's SIM operator name.
                s.simOperator = carrierName;
            }
            // The default manager may represent the other SIM. Never use it as a
            // measurement source when the per-subscription manager fails to initialize.
            if (s.noService) {
                out.add(s);
                continue;
            }
            SubSignal ss = readSubSignal(t);
            if (sub != null && ss.lteSinr != NA) {
                s.reportedLteSinr = ss.lteSinr;
                s.reportedLteSinrMs = ss.measurementElapsedRealtimeMs;
            }

            // ---- optional per-subscription cell query
            List<CellInfo> own = null;
            if (callbackCells != null && !callbackCells.isEmpty()) {
                own = callbackCells;
                s.perSubCells = true;
            } else if (perSubQuery) {
                own = requestCells(t);
                if (own == null || own.isEmpty()) {
                    own = hiddenGetAllCellInfo(tm, si.getSubscriptionId());
                }
                if (own != null && !own.isEmpty()) {
                    s.perSubCells = true;
                }
            }
            if (own == null || own.isEmpty()) {
                own = safeGetAll(t);
            }
            fillCells(s, own, ss, previous);
            // Many ROMs only expose cells through the default TelephonyManager;
            // use it as a second chance for the data SIM, never for the other one.
            if (!s.hasCell && s.defaultData) {
                fillCells(s, safeGetAll(tm), ss, previous);
                s.cellsFromDefaultTm = s.hasCell;
            }
            if (s.mcc.length() == 0) {
                String cc = si.getCountryIso();
                if (cc != null && cc.length() > 0) {
                    s.mcc = cc;
                }
            }
            out.add(s);
        }
        return out;
    }

    /** Null means the subscription lookup failed; it does not mean no cards are active. */
    private static List<SubscriptionInfo> queryActiveSubs(Context ctx) {
        if (granted(ctx, Manifest.permission.READ_PHONE_STATE)) {
            try {
                SubscriptionManager sm = (SubscriptionManager)
                        ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                if (sm != null) {
                    List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
                    return subs == null ? Collections.emptyList() : subs;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static List<SubscriptionInfo> activeSubs(Context ctx) {
        List<SubscriptionInfo> subs = queryActiveSubs(ctx);
        return subs == null ? Collections.emptyList() : subs;
    }

    static final int SLOT_UNAVAILABLE = -2, SUBS_UNKNOWN = Integer.MIN_VALUE;

    /** Resolve target before work; recheck using learned mappings only before committing. */
    static int currentSubId(Context ctx, int index, boolean learn) {
        List<SubscriptionInfo> subs = queryActiveSubs(ctx);
        if (subs == null) return granted(ctx, Manifest.permission.READ_PHONE_STATE)
                ? SUBS_UNKNOWN : SLOT_UNAVAILABLE;
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) return SUBS_UNKNOWN;
        if (learn) {
            List<Integer> ids = new ArrayList<>(subs.size());
            for (SubscriptionInfo si : subs) ids.add(si.getSubscriptionId());
            SlotMap.retainActive(ctx, ids);
        }
        // With multiple modems an unscoped manager is not reliably tied to slot 0.
        if (subs.isEmpty()) return index == 0 && phoneCount(tm) == 1 && defaultSimPresent(tm)
                ? -1 : SLOT_UNAVAILABLE;
        int count = learn ? phoneCount(tm) : 0;
        for (SubscriptionInfo si : subs) {
            int subId = si.getSubscriptionId();
            int slot = learn ? SlotMap.resolve(ctx, subId, si.getSimSlotIndex(), subs.size(), count)
                    : SlotMap.slotOf(ctx, subId);
            if (slot == index) return subId;
        }
        return SLOT_UNAVAILABLE;
    }

    private static boolean defaultSimPresent(TelephonyManager tm) {
        try {
            int state = tm.getSimState();
            return state == TelephonyManager.SIM_STATE_READY
                    || state == TelephonyManager.SIM_STATE_PIN_REQUIRED
                    || state == TelephonyManager.SIM_STATE_PUK_REQUIRED
                    || state == TelephonyManager.SIM_STATE_NETWORK_LOCKED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Pure "is this physical slot confidently empty?" decision used by SignalEngine to
     * publish a present=false Slot so the UI can say 无 SIM 卡 (instead of waiting forever
     * or keeping a stale card). It must never guess during a transient subscription
     * refresh: a slot is only reported absent when the subscription query succeeded and
     * either the slot does not exist, all slots are empty (slot 0 additionally requires
     * the default SIM state to say absent), or every active subscription has a learned
     * mapping to another slot. Unlearned mappings and failed subscription lookups return
     * false (unknown), never "absent".
     *
     * @param index            physical slot 0/1
     * @param phoneCount       physical slot count (clamped to 1..2)
     * @param activeSubCount   active subscriptions from a successful query
     * @param allActiveMapped  every active subscription has a learned SlotMap entry
     * @param mappedToIndex    at least one active subscription is mapped to this index
     * @param defaultSimPresent default TelephonyManager says its SIM is present
     */
    static boolean slotAbsentDecision(int index, int phoneCount, int activeSubCount,
                                      boolean allActiveMapped, boolean mappedToIndex,
                                      boolean defaultSimPresent) {
        if (index < 0 || index > 1) {
            return false;
        }
        int phones = Math.max(1, Math.min(phoneCount, 2));
        if (index >= phones) {
            return true; // e.g. slot 2 on a single-SIM phone: no such physical slot
        }
        if (activeSubCount <= 0) {
            if (index == 0) {
                return !defaultSimPresent;
            }
            // An empty successful subscription list leaves the second slot without any
            // active card. (Per-slot TelephonyManager.getSimState(int) is API 26 and is
            // deliberately not called here: it would add an unapproved API-24+ reference
            // just to distinguish a removed card from a user-disabled one.)
            return true;
        }
        if (activeSubCount >= phones) {
            return false; // every physical slot has an active subscription
        }
        if (!allActiveMapped || mappedToIndex) {
            return false; // mapping not learned yet, or this slot owns an active sub
        }
        return true; // mapped active subs occupy other slots; this slot has no active sub
    }

    /**
     * Android-side collector for {@link #slotAbsentDecision}. Returns false whenever the
     * lookup is uncertain (permission missing, subscription query failed, mapping not
     * learned), so the caller simply publishes nothing for that poll.
     */
    static boolean slotAbsent(Context ctx, int index) {
        if (index < 0 || index > 1) {
            return false;
        }
        if (!granted(ctx, Manifest.permission.READ_PHONE_STATE)) {
            return false;
        }
        List<SubscriptionInfo> subs = queryActiveSubs(ctx);
        if (subs == null) {
            return false;
        }
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) {
            return false;
        }
        boolean allMapped = true;
        boolean mappedToIndex = false;
        for (SubscriptionInfo si : subs) {
            int slot = SlotMap.slotOf(ctx, si.getSubscriptionId());
            if (slot < 0) {
                allMapped = false;
                break;
            }
            if (slot == index) {
                mappedToIndex = true;
            }
        }
        return slotAbsentDecision(index, phoneCount(tm), subs.size(), allMapped,
                mappedToIndex, defaultSimPresent(tm));
    }

    private static int phoneCount(TelephonyManager tm) {
        try {
            return tm.getPhoneCount();
        } catch (Exception e) {
            return 1;
        }
    }

    private static int defaultDataSubId() {
        try {
            return SubscriptionManager.getDefaultDataSubscriptionId();
        } catch (Exception e) {
            return -1;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static void fillBasics(Context ctx, Slot s, TelephonyManager t) {
        try {
            s.operator = nz(t.getNetworkOperatorName());
        } catch (Exception ignored) {
        }
        try {
            s.netTypeInt = t.getDataNetworkType();
        } catch (Exception ignored) {
            try {
                s.netTypeInt = t.getNetworkType();
            } catch (Exception ignored2) {
            }
        }
        s.netType = netTypeName(s.netTypeInt);
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                ServiceState state = t.getServiceState();
                if (state != null) s.noService = confirmsNoService(state.getState(), s.netTypeInt);
            } catch (RuntimeException ignored) {
                // Missing permission or a transient IPC error is not proof of radio loss.
            }
        }
        try {
            String op = t.getNetworkOperator();
            if (op != null && op.length() >= 4) {
                s.mcc = op.substring(0, 3);
                s.mnc = op.substring(3);
            }
        } catch (Exception ignored) {
        }
        try {
            s.simOperator = nz(t.getSimOperatorName());
        } catch (Exception ignored) {
        }
        try {
            s.roaming = t.isNetworkRoaming();
        } catch (Exception ignored) {
        }
        try {
            s.simState = simStateName(t.getSimState());
        } catch (Exception ignored) {
        }
    }

    static boolean confirmsNoService(int state, int dataType) {
        // A data-only subscription can have no voice service while LTE/NR is registered.
        return state == ServiceState.STATE_POWER_OFF || (dataType == TelephonyManager.NETWORK_TYPE_UNKNOWN
                && (state == ServiceState.STATE_OUT_OF_SERVICE || state == ServiceState.STATE_EMERGENCY_ONLY));
    }

    /** Per-subscription SignalStrength (authoritative for the SIM, even when cells are shared). */
    static final class SubSignal {
        int rsrp = NA;
        int rsrq = NA;
        int sinr = NA;
        int rssi = NA;
        int level = NA;
        int ta = NA;
        String rat = "";
        int nrRsrp = NA, nrRsrq = NA, nrSinr = NA, nrLevel = NA;
        int lteRsrp = NA, lteRsrq = NA, lteSinr = NA, lteRssi = NA;
        int lteLevel = NA, lteTa = NA;
        String networkMode = "";
        long measurementElapsedRealtimeMs = -1L;
    }

    private static SubSignal readSubSignal(TelephonyManager t) {
        if (Build.VERSION.SDK_INT < 29) {
            return new SubSignal();
        }
        try {
            ServiceState state = null;
            try {
                state = t.getServiceState();
            } catch (Exception ignored) {
            }
            SubSignal s = parseSignal(t.getSignalStrength(), state);
            if (s == null) {
                return new SubSignal();
            }
            // API 29's SignalStrength has no public measurement timestamp. This is a
            // synchronous per-subscription read, so the time it returned is the best
            // available arrival stamp. Without it fillCells()/fillSignalOnly() produced
            // rsrp with stamp -1 and acceptLocked() dropped every signal-only poll on
            // API 29 (also leaving LTE SINR/TA and networkMode unfilled). API 30+ keeps
            // the modem timestamp, so a future/missing modem stamp still stays invalid.
            s.measurementElapsedRealtimeMs = arrivalSignalStamp(
                    s.measurementElapsedRealtimeMs, SystemClock.elapsedRealtime(),
                    Build.VERSION.SDK_INT);
            return s;
        } catch (Exception e) {
            return new SubSignal();
        }
    }

    /**
     * Pure timestamp rule for a synchronous {@code getSignalStrength()} read: API 29
     * exposes no timestamp, so its arrival time is used; API 30+ keeps the modem's own
     * timestamp (a missing/zero/future one stays invalid instead of being revived), and
     * API 24-28 do not use this path at all. Host-testable.
     */
    static long arrivalSignalStamp(long parsedStamp, long arrivalElapsedMs, int sdkInt) {
        if (parsedStamp > 0L) {
            return parsedStamp;
        }
        return sdkInt == 29 ? arrivalElapsedMs : -1L;
    }

    /** Converts a raw SignalStrength into our per-SIM view; null when it carries nothing. */
    static SubSignal parseSignal(android.telephony.SignalStrength ss) {
        return parseSignal(ss, null);
    }

    /**
     * API 29+ SignalStrength can contain BOTH the LTE anchor and the NR leg in NSA.
     * Old code returned the first list item, so a list ordered LTE-first yielded LTE
     * RSRP while the UI called it 5G. We now keep the two sets apart and use the NR
     * SS-RSRP / SS-SINR fields for NR.
     */
    static SubSignal parseSignal(android.telephony.SignalStrength ss, ServiceState state) {
        if (ss == null) {
            return null;
        }
        SubSignal out = new SubSignal();
        if (Build.VERSION.SDK_INT >= 30) {
            out.measurementElapsedRealtimeMs = SignalEngine.checkedMeasurementTime(
                    ss.getTimestampMillis(), SystemClock.elapsedRealtime());
        }
        if (Build.VERSION.SDK_INT < 29) {
            // getCellSignalStrengths() is API 29+.  Android 7-9 only expose the
            // legacy getters; calling the new method would throw an uncaught
            // NoSuchMethodError on the callback thread.
            // The unified getCellSignalStrengths() list (and its LTE accessors) is
            // API 29+.  APIs 24-28 may only expose the legacy GSM/CDMA getters;
            // LTE/NR values still arrive through CellInfo polling on those devices.
            int asu = ss.getGsmSignalStrength();
            if (asu >= 0 && asu < 99) {
                out.rat = "GSM";
                out.rsrp = -113 + 2 * asu;
                out.level = ss.getLevel();
            }
            return out.rsrp == NA && out.rat.length() == 0 ? null : out;
        }
        String legacyRat = "";
        int legacyRsrp = NA, legacyLevel = NA;
        try {
            for (android.telephony.CellSignalStrength css : ss.getCellSignalStrengths()) {
                if (css instanceof android.telephony.CellSignalStrengthNr) {
                    android.telephony.CellSignalStrengthNr nr =
                            (android.telephony.CellSignalStrengthNr) css;
                    int r = goodRsrp(nr.getSsRsrp());
                    if (r != NA) {
                        out.nrRsrp = r;
                        out.nrRsrq = goodRsrq(nr.getSsRsrq());
                        out.nrSinr = goodSinr(normSinr(nr.getSsSinr()));
                        out.nrLevel = nr.getLevel();
                    }
                }
                if (css instanceof CellSignalStrengthLte) {
                    CellSignalStrengthLte lte = (CellSignalStrengthLte) css;
                    int r = goodRsrp(lteRsrp(lte));
                    if (r != NA) {
                        out.lteRsrp = r;
                        out.lteRsrq = goodRsrq(lteRsrq(lte));
                        out.lteSinr = goodSinr(lteSinr(lte));
                        out.lteRssi = lteRssi(lte);
                        out.lteLevel = lte.getLevel();
                        int ta = lte.getTimingAdvance();
                        out.lteTa = valid(ta, Integer.MAX_VALUE) ? ta : NA;
                    }
                }
                if (css instanceof CellSignalStrengthWcdma) {
                    if (legacyRat.length() == 0) {
                        legacyRat = "WCDMA";
                        legacyRsrp = goodRsrp(css.getDbm());
                        legacyLevel = css.getLevel();
                    }
                }
                if (css instanceof CellSignalStrengthGsm) {
                    if (legacyRat.length() == 0) {
                        legacyRat = "GSM";
                        legacyRsrp = goodRsrp(css.getDbm());
                        legacyLevel = css.getLevel();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        boolean hasNr = out.nrRsrp != NA;
        boolean hasLte = out.lteRsrp != NA;
        if (hasNr) {
            out.rat = "NR";
            out.rsrp = out.nrRsrp;
            out.rsrq = out.nrRsrq;
            out.sinr = out.nrSinr;
            out.level = out.nrLevel;
            out.ta = NA;
            out.rssi = NA;
            out.networkMode = networkMode(hasLte, state);
        } else if (hasLte) {
            out.rat = "LTE";
            out.rsrp = out.lteRsrp;
            out.rsrq = out.lteRsrq;
            out.sinr = out.lteSinr;
            out.rssi = out.lteRssi;
            out.level = out.lteLevel;
            out.ta = out.lteTa;
            out.networkMode = "LTE";
        } else if (legacyRat.length() > 0) {
            out.rat = legacyRat;
            out.rsrp = legacyRsrp;
            out.level = legacyLevel;
        }
        return out.rsrp == NA && out.rat.length() == 0 ? null : out;
    }

    /** The value must be a negative dBm RSRP within the standard -200..0 window. */
    private static int goodRsrp(int v) {
        return v != NA && v < 0 && v >= -200 ? v : NA;
    }

    private static int goodRsrq(int v) {
        // NR SS-RSRQ can legitimately be positive (TS 38.215 allows up to +20 dB).
        // Keep the generous lower guard used by older/vendor readings.
        return v != NA && v <= 20 && v >= -50 ? v : NA;
    }

    private static int goodSinr(int v) {
        return v != NA && v >= -30 && v <= 60 ? v : NA;
    }

    /** SA when data is actually NR; NSA when NR is active over a non-NR data bearer. */
    private static String networkMode(boolean hasLte, ServiceState state) {
        if (state != null) {
            try {
                // These ServiceState accessors are not in the public compile-time SDK.
                java.lang.reflect.Method m = state.getClass().getMethod("getDataNetworkType");
                Object value = m.invoke(state);
                int data = value instanceof Integer ? (Integer) value : -1;
                if (data == TelephonyManager.NETWORK_TYPE_NR) return "SA";
                if (Build.VERSION.SDK_INT >= 29) {
                    java.lang.reflect.Method nm = state.getClass().getMethod("getNrState");
                    Object nr = nm.invoke(state);
                    if (nr instanceof Integer && (Integer) nr == 3) return "NSA";
                }
            } catch (Throwable ignored) {
                try {
                    if (state.toString().contains("nrState=CONNECTED")) return "NSA";
                } catch (Throwable ignored2) {
                }
            }
        }
        return hasLte ? "NSA" : "SA";
    }

    /**
     * Resolve the label shown as "4G/5G 组网" from all available evidence.
     *
     * <p>On some ROMs the per-subscription SignalStrength carries no usable timestamp
     * (so {@link #fillCells} cannot copy {@code ss.networkMode}) or has no NR/LTE
     * values at all while CellInfo still reports a serving cell. In that case the old
     * code left {@code networkMode} empty and the home page showed "—". Derive a
     * best-effort SA / NSA / LTE label from the serving RAT and the data network type
     * instead. A known SA/NSA value (from ServiceState) always wins.
     *
     * @param current    existing value, may be null/empty
     * @param tech       serving RAT ("NR", "LTE", ...), may be null/empty
     * @param netTypeInt TelephonyManager data network type (NETWORK_TYPE_*)
     * @param lteSignal  whether an LTE signal leg is present (NSA anchor evidence)
     */
    static String resolveNetworkMode(String current, String tech, int netTypeInt,
                                     boolean lteSignal) {
        if ("NR".equals(tech)) {
            if ("SA".equals(current) || "NSA".equals(current)) {
                return current;
            }
            if (netTypeInt == TelephonyManager.NETWORK_TYPE_NR) {
                return "SA";
            }
            if (netTypeInt == TelephonyManager.NETWORK_TYPE_LTE || lteSignal) {
                return "NSA";
            }
            // Serving cell is NR but the data type is unknown: do not leave a blank
            // "—" just because a ROM hides that field.
            return "SA";
        }
        if ("LTE".equals(tech)) {
            return "NSA".equals(current) ? "NSA" : "LTE";
        }
        if (current != null && current.length() > 0) {
            return current;
        }
        if (netTypeInt == TelephonyManager.NETWORK_TYPE_NR) {
            return "SA";
        }
        if (netTypeInt == TelephonyManager.NETWORK_TYPE_LTE) {
            return "LTE";
        }
        return "";
    }

    /**
     * Reads serving cell + neighbours; separate so the caller can retry with another TM.
     *
     * Dual-SIM problem: most frameworks return the SAME getAllCellInfo() list for every
     * subscription (the data SIM's cells). The per-subscription SignalStrength, however,
     * is correct. So when the list mixes RATs — or holds several cells — the serving cell
     * for this SIM is the registered cell whose RAT matches this SIM's data network type
     * and whose RSRP is closest to this SIM's own SignalStrength.
     */
    private static void fillCells(Slot s, List<CellInfo> infos, SubSignal ss, Slot previous) {
        if (infos == null) {
            infos = new ArrayList<>();
        }
        SubSignal reference = ss;
        if (Build.VERSION.SDK_INT >= 30 && ss != null && SignalEngine.measurementAgeMs(
                ss.measurementElapsedRealtimeMs, SystemClock.elapsedRealtime()) >= SignalEngine.UI_STALE_MS) {
            reference = null;
        }
        String wantRat = reference != null && !reference.rat.isEmpty()
                ? reference.rat : ratOfNetType(s.netTypeInt);
        {
            CellInfo best = null;
            Neighbor bestN = null;
            double bestScore = Double.MAX_VALUE;
            boolean mixedRat = false;
            boolean bestPlmnMatch = true;
            String lastKey = previous != null && previous.hasCell && previous.subId == s.subId
                    ? cellKey(previous.tech, previous.pci, previous.arfcn, previous.cellId) : null;
            for (CellInfo ci : infos) {
                if (!ci.isRegistered()) {
                    continue;
                }
                Neighbor n = describe(ci);
                if (n == null) {
                    continue;
                }
                repairSignedNr(n, reference);
                if (!wantRat.isEmpty() && !wantRat.equals(n.tech)) {
                    mixedRat = true;
                    // The shared getAllCellInfo list can briefly contain only the OTHER SIM's
                    // cell after a RAT change. Do not attribute that cell to this slot unless
                    // this SIM's own SignalStrength corroborates the same RAT (e.g. an LTE
                    // anchor in NSA). Leave it signal-only until the correct cell appears.
                    boolean sameRatSignal = reference != null && (
                            ("NR".equals(n.tech) && reference.nrRsrp != NA)
                            || ("LTE".equals(n.tech) && reference.lteRsrp != NA));
                    if (!sameRatSignal) continue;
                }
                boolean ratMatch = wantRat.isEmpty() || wantRat.equals(n.tech);
                boolean plmnMatch = plmnMatches(s, ci);
                // RAT match dominates, then PLMN, then signal closeness, with hysteresis
                // towards the cell this slot already owned (prevents 1 Hz flapping).
                int weight = rating(n, wantRat, plmnMatch, reference, lastKey);
                if (weight < bestScore) {
                    bestScore = weight;
                    best = ci;
                    bestN = n;
                    bestPlmnMatch = plmnMatch;
                }
            }
            if (best != null) {
                // plmnMatches() compares the cell's PLMN with the registered one.
                // take() calls applyIdentity() and overwrites s.mcc/s.mnc with the
                // cell's own PLMN, so the comparison must be captured before take().
                take(s, best, bestN);
                s.inferred = mixedRat; // more than one RAT in the shared list
                s.plmnMismatch = !bestPlmnMatch;
            }
            // neighbours: only cells of this SIM's RAT, excluding the serving one
            for (CellInfo ci : infos) {
                if (ci.isRegistered()) {
                    continue;
                }
                Neighbor n = describe(ci);
                if (n == null) {
                    continue;
                }
                repairSignedNr(n, null);
                if (!wantRat.isEmpty() && !wantRat.equals(n.tech)) {
                    continue;
                }
                boolean dup = false;
                for (Neighbor e : s.neighbors) {
                    if (e.pci == n.pci && e.arfcn == n.arfcn) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    s.neighbors.add(n);
                }
            }
        }
        if (!s.hasCell) {
            fillSignalOnly(s, ss);
        } else {
            // CellInfo is the measurement stream that keeps moving on devices where the
            // cached getSignalStrength() value can stay frozen for minutes (observed on
            // RMX5010: SS-RSRP -72 for 3+ minutes while the serving cell's SS-RSRP went
            // -74 -> -79).  Keep the cell's own values and use SignalStrength only to fill
            // fields the cell sample does not provide (for example LTE SINR here).
            // Only the source of the RSRP can set its age. A supplemental RSRQ,
            // SINR or RSSI must never rejuvenate a cached CellInfo RSRP.
            boolean missingRsrp = s.rsrp == NA;
            boolean canSupplyRsrp = missingRsrp && ss != null && ss.measurementElapsedRealtimeMs > 0L
                    && ss.measurementElapsedRealtimeMs >= s.cellIdentityElapsedRealtimeMs;
            if (canSupplyRsrp || (ss != null && ss.measurementElapsedRealtimeMs > 0
                    && s.measurementElapsedRealtimeMs > 0
                    && Math.abs(ss.measurementElapsedRealtimeMs - s.measurementElapsedRealtimeMs)
                    < SignalEngine.UI_STALE_MS)) {
                s.subSignal = fillMissingSignal(s, ss);
                if (missingRsrp && s.rsrp != NA) {
                    // This is a SignalStrength RSRP, not a fresher copy of CellInfo.
                    s.measurementElapsedRealtimeMs = ss.measurementElapsedRealtimeMs;
                    // Do not export supplemental CellInfo measurements from a different age.
                    s.rsrq = s.sinr = s.rssi = s.level = s.ta = NA;
                    fillMissingSignal(s, ss);
                }
            }
        }
        if (ss != null && (ss.measurementElapsedRealtimeMs > 0L && s.measurementElapsedRealtimeMs > 0L
                && Math.abs(ss.measurementElapsedRealtimeMs - s.measurementElapsedRealtimeMs)
                < SignalEngine.UI_STALE_MS)) {
            s.networkMode = ss.networkMode;
            s.rawLteRsrp = ss.lteRsrp;
            s.rawLteRsrq = ss.lteRsrq;
            s.rawLteSinr = ss.lteSinr;
            s.rawLteRssi = ss.lteRssi;
            s.rawNrRsrp = ss.nrRsrp;
            s.rawNrRsrq = ss.nrRsrq;
            s.rawNrSinr = ss.nrSinr;
        }
        // Even when SignalStrength is absent/stale, the 4G/5G topology label must not
        // degrade to "—" while we have a serving RAT or a data network type.
        s.networkMode = resolveNetworkMode(s.networkMode, s.tech, s.netTypeInt,
                (ss != null && ss.lteRsrp != NA) || s.rawLteRsrp != NA);
        if (s.rsrp != NA) {
            // The serving RAT's raw fields describe the chosen measurement, not an
            // older cached SignalStrength; it is safe even with no SignalStrength.
            if ("NR".equals(s.tech)) {
                s.rawNrRsrp = s.rsrp;
                s.rawNrRsrq = s.rsrq;
                s.rawNrSinr = s.sinr;
            } else if ("LTE".equals(s.tech)) {
                s.rawLteRsrp = s.rsrp;
                s.rawLteRsrq = s.rsrq;
                s.rawLteSinr = s.sinr;
                s.rawLteRssi = s.rssi;
            }
        }
        s.rawRsrp = s.rsrp;
        s.rawRsrq = s.rsrq;
        s.rawSinr = s.sinr;
        s.rawRssi = s.rssi;
        if (s.neighbors.size() > 1) {
            Collections.sort(s.neighbors, (a, b) -> b.rsrp - a.rsrp);
        }
    }

    /**
     * Fills only fields missing from the CellInfo-derived serving-cell sample.  Returns
     * true when at least one value came from the per-SIM SignalStrength object.
     */
    static boolean fillMissingSignal(Slot s, SubSignal ss) {
        if (ss == null) {
            return false;
        }
        boolean used = false;
        if ("NR".equals(s.tech)) {
            if (s.rsrp == NA && ss.nrRsrp != NA) {
                s.rsrp = ss.nrRsrp;
                used = true;
            }
            if (s.rsrq == NA && ss.nrRsrq != NA) {
                s.rsrq = ss.nrRsrq;
                used = true;
            }
            if (s.sinr == NA && ss.nrSinr != NA) {
                s.sinr = ss.nrSinr;
                used = true;
            }
            if (s.level == NA && ss.nrLevel != NA) {
                s.level = ss.nrLevel;
                used = true;
            }
        } else if ("LTE".equals(s.tech)) {
            if (s.rsrp == NA && ss.lteRsrp != NA) {
                s.rsrp = ss.lteRsrp;
                used = true;
            }
            if (s.rsrq == NA && ss.lteRsrq != NA) {
                s.rsrq = ss.lteRsrq;
                used = true;
            }
            if (s.sinr == NA && ss.lteSinr != NA) {
                s.sinr = ss.lteSinr;
                used = true;
            }
            if (s.rssi == NA && ss.lteRssi != NA) {
                s.rssi = ss.lteRssi;
                used = true;
            }
            if (s.level == NA && ss.lteLevel != NA) {
                s.level = ss.lteLevel;
                used = true;
            }
            if (s.ta == NA && ss.lteTa != NA) {
                s.ta = ss.lteTa;
                used = true;
            }
        } else if (ss.rsrp != NA && ss.rat.equals(s.tech)) {
            if (s.rsrp == NA) {
                s.rsrp = ss.rsrp;
                used = true;
            }
            if (s.rsrq == NA && ss.rsrq != NA) {
                s.rsrq = ss.rsrq;
                used = true;
            }
            if (s.sinr == NA && ss.sinr != NA) {
                s.sinr = ss.sinr;
                used = true;
            }
            if (s.rssi == NA && ss.rssi != NA) {
                s.rssi = ss.rssi;
                used = true;
            }
            if (s.level == NA && ss.level != NA) {
                s.level = ss.level;
                used = true;
            }
            if (s.ta == NA && ss.ta != NA) {
                s.ta = ss.ta;
                used = true;
            }
        }
        return used;
    }

    private static List<CellInfo> safeGetAll(TelephonyManager t) {
        try {
            return t.getAllCellInfo();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Public per-subscription cell query (API 29+): this is the officially supported way
     * to ask the modem for one SIM's cells and it works on ROMs where getAllCellInfo() is
     * shared. Blocks until the callback arrives, so only call it off the UI thread.
     */
    private static List<CellInfo> requestCells(TelephonyManager t) {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final List<CellInfo>[] box = new List[1];
        try {
            t.requestCellInfoUpdate(Runnable::run, new TelephonyManager.CellInfoCallback() {
                @Override
                public void onCellInfo(List<CellInfo> cellInfo) {
                    box[0] = cellInfo;
                    latch.countDown();
                }

                @Override
                public void onError(int errorCode, Throwable detail) {
                    perSubStatus = "requestCellInfoUpdate \u5931\u8d25 code=" + errorCode;
                    latch.countDown();
                }
            });
        } catch (Throwable e) {
            perSubStatus = "requestCellInfoUpdate \u5f02\u5e38\uff1a" + e.getClass().getSimpleName();
            return null;
        }
        try {
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (box[0] == null || box[0].isEmpty()) {
            return null;
        }
        perSubWorked = true;
        perSubStatus = "requestCellInfoUpdate \u6210\u529f\uff08" + box[0].size() + " \u6761\uff09";
        return box[0];
    }

    /** Hidden {@code getAllCellInfo(int subId)} — normally blocked by the hidden-API policy. */
    @SuppressWarnings("unchecked")
    private static List<CellInfo> hiddenGetAllCellInfo(TelephonyManager tm, int subId) {
        try {
            java.lang.reflect.Method m = TelephonyManager.class.getDeclaredMethod(
                    "getAllCellInfo", int.class);
            m.setAccessible(true);
            Object r = m.invoke(tm, subId);
            if (r instanceof List && !((List<?>) r).isEmpty()) {
                perSubStatus = "\u9690\u85cf API getAllCellInfo(subId) \u6210\u529f";
                return (List<CellInfo>) r;
            }
            return null;
        } catch (Throwable e) {
            perSubStatus = "\u9690\u85cf API \u88ab\u62e6\u622a\uff1a" + e.getClass().getSimpleName();
            return null;
        }
    }

    private static String cellKey(Neighbor n) {
        return cellKey(n.tech, n.pci, n.arfcn, n.cellId);
    }

    private static String cellKey(String tech, int pci, int arfcn, long cellId) {
        return tech + "|" + pci + "|" + arfcn + "|" + cellId;
    }

    static int rating(Neighbor n, String wantRat, boolean plmnMatch, SubSignal ss,
                      String lastKey) {
        boolean ratMatch = wantRat.isEmpty() || wantRat.equals(n.tech);
        int reference = ss == null ? NA : "NR".equals(n.tech) ? ss.nrRsrp
                : "LTE".equals(n.tech) ? ss.lteRsrp : n.tech.equals(ss.rat) ? ss.rsrp : NA;
        // A missing value is not a perfect (zero-distance) match. Keep the
        // penalty below PLMN/RAT weights but above any valid dBm distance.
        int measured = goodRsrp(n.rsrp);
        int score = measured == NA ? 250 : reference == NA ? 0 : Math.abs(measured - reference);
        int weight = (ratMatch ? 0 : 1000) + (plmnMatch ? 0 : 500) + score;
        // Hysteresis: stay on the cell this slot already owned unless another candidate
        // is clearly better. Without it, two cells with similar RSRP flip every second.
        if (lastKey != null && lastKey.equals(cellKey(n))) {
            weight -= 12;
        }
        return weight;
    }

    private static String ratOfNetType(int type) {
        switch (type) {
            case 20:
                return "NR";
            case 13:
                return "LTE";
            case 3:
            case 8:
            case 9:
            case 10:
            case 15:
                return "WCDMA";
            case 1:
            case 2:
            case 16:
                return "GSM";
            default:
                return "";
        }
    }

    private static void take(Slot s, CellInfo ci, Neighbor n) {
        s.hasCell = true;
        s.tech = n.tech;
        s.band = n.band;
        s.arfcn = n.arfcn;
        s.pci = n.pci;
        s.cellId = n.cellId;
        s.rsrp = goodRsrp(n.rsrp);
        s.rsrq = n.rsrq;
        s.sinr = n.sinr;
        long stampMs = Build.VERSION.SDK_INT >= 30 ? ci.getTimestampMillis()
                : ci.getTimeStamp() / 1_000_000L;
        s.cellIdentityElapsedRealtimeMs = SignalEngine.checkedMeasurementTime(
                stampMs, SystemClock.elapsedRealtime());
        if (s.rsrp != NA) s.measurementElapsedRealtimeMs = s.cellIdentityElapsedRealtimeMs;
        applyIdentity(null, s, ci);
    }

    /** PLMN of a cell vs. the PLMN this SIM is registered on. */
    private static boolean plmnMatches(Slot s, CellInfo ci) {
        if (s.mcc.length() == 0) {
            return true;
        }
        int cellMcc = -1;
        int cellMnc = -1;
        try {
            String op = null;
            if (ci instanceof CellInfoLte) {
                CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
                if (Build.VERSION.SDK_INT >= 28) {
                    op = id == null ? null : id.getMccString() == null ? null
                            : id.getMccString() + id.getMncString();
                }
            } else if (Build.VERSION.SDK_INT >= 29
                    && ci instanceof android.telephony.CellInfoNr) {
                android.telephony.CellIdentityNr id =
                        (android.telephony.CellIdentityNr) ((android.telephony.CellInfoNr) ci)
                                .getCellIdentity();
                op = id.getMccString() == null ? null : id.getMccString() + id.getMncString();
            } else if (ci instanceof CellInfoWcdma) {
                CellIdentityWcdma id = ((CellInfoWcdma) ci).getCellIdentity();
                if (Build.VERSION.SDK_INT >= 28) {
                    op = id == null ? null : id.getMccString() == null ? null
                            : id.getMccString() + id.getMncString();
                }
            } else if (ci instanceof CellInfoGsm) {
                CellIdentityGsm id = ((CellInfoGsm) ci).getCellIdentity();
                if (Build.VERSION.SDK_INT >= 28) {
                    op = id == null ? null : id.getMccString() == null ? null
                            : id.getMccString() + id.getMncString();
                }
            }
            if (op == null || op.length() < 4) {
                return true; // unknown PLMN: do not drop data we cannot judge
            }
            cellMcc = Integer.parseInt(op.substring(0, 3));
            cellMnc = Integer.parseInt(op.substring(3).replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return true;
        }
        int myMnc;
        try {
            myMnc = Integer.parseInt(s.mnc.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return true;
        }
        int myMcc;
        try {
            myMcc = Integer.parseInt(s.mcc.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return true;
        }
        return cellMcc == myMcc && cellMnc == myMnc;
    }

    /**
     * Per-subscription signal strength (API 28+) used when the framework exposes no
     * cell identity for this SIM: at least the values are slot-specific.
     */
    private static void fillSignalOnly(Slot s, SubSignal ss) {
        if (ss == null || ss.rsrp == NA) {
            return;
        }
        s.rsrp = ss.rsrp;
        s.rsrq = ss.rsrq;
        s.sinr = ss.sinr;
        s.rssi = ss.rssi;
        s.level = ss.level;
        s.ta = ss.ta;
        if (ss.rat.length() > 0) {
            s.tech = ss.rat;
        }
        s.networkMode = resolveNetworkMode(ss.networkMode, s.tech, s.netTypeInt,
                ss.lteRsrp != NA);
        s.signalOnly = true;
        s.measurementElapsedRealtimeMs = ss.measurementElapsedRealtimeMs;
    }

    private static String simStateName(int st) {
        switch (st) {
            case TelephonyManager.SIM_STATE_READY:
                return "\u5c31\u7eea";
            case TelephonyManager.SIM_STATE_ABSENT:
                return "\u65e0\u5361";
            case TelephonyManager.SIM_STATE_PIN_REQUIRED:
                return "\u9700 PIN";
            case TelephonyManager.SIM_STATE_PUK_REQUIRED:
                return "\u9700 PUK";
            case TelephonyManager.SIM_STATE_NETWORK_LOCKED:
                return "\u7f51\u7edc\u9501";
            case TelephonyManager.SIM_STATE_NOT_READY:
                return "\u672a\u5c31\u7eea";
            default:
                return "\u672a\u77e5";
        }
    }

    static String netTypeName(int t) {
        switch (t) {
            case TelephonyManager.NETWORK_TYPE_GPRS:
                return "GPRS (2G)";
            case TelephonyManager.NETWORK_TYPE_EDGE:
                return "EDGE (2G)";
            case TelephonyManager.NETWORK_TYPE_GSM:
                return "GSM (2G)";
            case TelephonyManager.NETWORK_TYPE_UMTS:
                return "UMTS (3G)";
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:
            case TelephonyManager.NETWORK_TYPE_HSPA:
                return "HSPA (3G)";
            case TelephonyManager.NETWORK_TYPE_HSPAP:
                return "HSPA+ (3G)";
            case TelephonyManager.NETWORK_TYPE_TD_SCDMA:
                return "TD-SCDMA (3G)";
            case TelephonyManager.NETWORK_TYPE_CDMA:
                return "CDMA (2G)";
            case TelephonyManager.NETWORK_TYPE_EVDO_0:
            case TelephonyManager.NETWORK_TYPE_EVDO_A:
            case TelephonyManager.NETWORK_TYPE_EVDO_B:
                return "EVDO (3G)";
            case TelephonyManager.NETWORK_TYPE_1xRTT:
                return "1xRTT (2G)";
            case TelephonyManager.NETWORK_TYPE_LTE:
                return "LTE (4G)";
            case TelephonyManager.NETWORK_TYPE_NR:
                return "NR (5G)";
            case TelephonyManager.NETWORK_TYPE_IWLAN:
                return "IWLAN";
            case TelephonyManager.NETWORK_TYPE_UNKNOWN:
                return "\u672a\u77e5";
            default:
                return "\u7f51\u7edc#" + t;
        }
    }

    /** Normalises vendor-specific SINR scaling (some report 0.1 dB units). */
    private static int normSinr(int v) {
        if (v == NA || v == Integer.MAX_VALUE) {
            return NA;
        }
        if (Math.abs(v) > 100) {
            return Math.round(v / 10f);
        }
        return v;
    }

    // RSRP/RSRQ/RSSNR accessors only exist from API 26; below that the legacy
    // getDbm() equivalent is used so the app still runs on Android 7.
    private static int lteRsrp(CellSignalStrengthLte ss) {
        if (Build.VERSION.SDK_INT >= 26) {
            int v = ss.getRsrp();
            return valid(v, -200) ? v : NA;
        }
        int v = ss.getDbm();
        return valid(v, -200) ? v : NA;
    }

    private static int lteRsrq(CellSignalStrengthLte ss) {
        if (Build.VERSION.SDK_INT >= 26) {
            int v = ss.getRsrq();
            return valid(v, -200) ? v : NA;
        }
        return NA;
    }

    private static int lteSinr(CellSignalStrengthLte ss) {
        if (Build.VERSION.SDK_INT >= 26) {
            return normSinr(ss.getRssnr());
        }
        return NA;
    }

    private static int lteRssi(CellSignalStrengthLte ss) {
        if (Build.VERSION.SDK_INT >= 29) {
            int v = ss.getRssi();
            return v == Integer.MAX_VALUE ? NA : v;
        }
        return NA;
    }

    private static Neighbor describe(CellInfo ci) {
        Neighbor n = new Neighbor();
        if (ci instanceof CellInfoLte) {
            CellInfoLte c = (CellInfoLte) ci;
            CellIdentityLte id = c.getCellIdentity();
            CellSignalStrengthLte ss = c.getCellSignalStrength();
            n.tech = "LTE";
            if (id != null) {
                n.arfcn = valid(id.getEarfcn(), 65535) ? id.getEarfcn() : NA;
                n.pci = valid(id.getPci(), 65535) ? id.getPci() : NA;
                long v = id.getCi();
                n.cellId = validCellId(v, MAX_LTE_CI) ? v : -1L;
            }
            if (ss != null) {
                n.rsrp = lteRsrp(ss);
                n.rsrq = lteRsrq(ss);
                n.sinr = lteSinr(ss);
            }
            n.band = n.arfcn != NA ? Arfcn.lteBandOfEarfcn(n.arfcn) : null;
            return n;
        }
        if (Build.VERSION.SDK_INT >= 29 && ci instanceof android.telephony.CellInfoNr) {
            android.telephony.CellInfoNr c = (android.telephony.CellInfoNr) ci;
            android.telephony.CellIdentityNr id = (android.telephony.CellIdentityNr) c.getCellIdentity();
            android.telephony.CellSignalStrengthNr ss = (android.telephony.CellSignalStrengthNr) c.getCellSignalStrength();
            n.tech = "NR";
            int nrarfcn = NA;
            if (id != null) {
                nrarfcn = valid(id.getNrarfcn(), 1000000) ? id.getNrarfcn() : NA;
                n.pci = valid(id.getPci(), 65535) ? id.getPci() : NA;
                long v = id.getNci();
                n.cellId = validCellId(v, MAX_NR_NCI) ? v : -1L;
            }
            if (ss != null) {
                // Huawei LIO-AN00 (Android 10) exposes the NR CellInfo measurements
                // with a positive sign (e.g. +89), while its SignalStrength has the
                // same value as -89 dBm. RSRP can never be positive, so normalise
                // it here; otherwise goodRsrp() rejects every CellInfo NR sample.
                int rsrp = ss.getSsRsrp();
                if (rsrp > 0) rsrp = -rsrp;
                n.rsrp = valid(rsrp, -200) ? rsrp : NA;
                n.rsrq = valid(ss.getSsRsrq(), -200) ? ss.getSsRsrq() : NA;
                n.sinr = normSinr(ss.getSsSinr());
            }
            if (nrarfcn != NA) {
                n.arfcn = nrarfcn;
                n.band = Arfcn.nrBandOfArfcn(nrarfcn);
            }
            return n;
        }
        if (ci instanceof CellInfoGsm) {
            CellInfoGsm c = (CellInfoGsm) ci;
            CellIdentityGsm id = c.getCellIdentity();
            CellSignalStrengthGsm ss = c.getCellSignalStrength();
            n.tech = "GSM";
            if (id != null) {
                n.arfcn = valid(id.getArfcn(), 1023) ? id.getArfcn() : NA;
                n.pci = valid(id.getBsic(), 63) ? id.getBsic() : NA;
                long v = id.getCid();
                n.cellId = validCellId(v, MAX_GSM_CID) ? v : -1L;
            }
            if (ss != null) {
                int v = ss.getDbm();
                n.rsrp = valid(v, Integer.MAX_VALUE) ? v : NA;
                n.rsrq = NA;
                n.sinr = NA;
            }
            n.band = "GSM";
            return n;
        }
        if (ci instanceof CellInfoWcdma) {
            CellInfoWcdma c = (CellInfoWcdma) ci;
            CellIdentityWcdma id = c.getCellIdentity();
            CellSignalStrengthWcdma ss = c.getCellSignalStrength();
            n.tech = "WCDMA";
            if (id != null) {
                n.arfcn = valid(id.getUarfcn(), 16383) ? id.getUarfcn() : NA;
                n.pci = valid(id.getPsc(), 511) ? id.getPsc() : NA;
                long v = id.getCid();
                n.cellId = validCellId(v, MAX_UMTS_CI) ? v : -1L;
            }
            if (ss != null) {
                n.rsrp = ss.getDbm();
                n.rsrq = NA;
                n.sinr = NA;
            }
            n.band = "UMTS";
            return n;
        }
        return null;
    }

    /**
     * Repairs the sign-inverted NR measurements of the Huawei Android 10 CellInfo path.
     * RSRP is always negative. RSRQ can be positive per spec, so only negate it when the
     * same SIM's SignalStrength carries the opposite sign (within 2 dB rounding tolerance).
     */
    private static void repairSignedNr(Neighbor n, SubSignal ss) {
        if (!"NR".equals(n.tech)) {
            return;
        }
        if (n.rsrp != NA && n.rsrp > 0) {
            n.rsrp = -n.rsrp;
        }
        if (ss != null && n.rsrq != NA && n.rsrq > 0
                && ss.nrRsrq != NA && Math.abs(ss.nrRsrq + n.rsrq) <= 2) {
            n.rsrq = -n.rsrq;
        }
    }

    private static boolean valid(int v, int sentinel) {
        return v != NA && v != sentinel && v != Integer.MAX_VALUE && v != 0x7FFFFFFF;
    }

    // 3GPP cell identity widths: LTE ECI / UMTS CI are 28 bit, NR NCI is 36 bit,
    // GSM CID is 16 bit. Long is used because the framework exposes them as int/long
    // with Integer.MAX_VALUE / CellInfo.UNAVAILABLE_LONG as "unavailable" sentinels.
    private static final long MAX_LTE_CI = 268435455L;       // 2^28 - 1
    private static final long MAX_UMTS_CI = 268435455L;      // 2^28 - 1
    private static final long MAX_NR_NCI = 68719476735L;     // 2^36 - 1
    private static final long MAX_GSM_CID = 65535L;          // 2^16 - 1

    /**
     * CellInfo.UNAVAILABLE (Integer.MAX_VALUE) was not excluded before, so an unknown LTE
     * CI became cellId=2147483647 and showed up in the UI/CSV/track data and matched the
     * wrong 工参 cell. Also reject CellInfo.UNAVAILABLE_LONG, 0xFFFFFFFF and negatives.
     */
    static boolean validLong(long v) {
        return v >= 0L && v != Long.MAX_VALUE && v != 0xFFFFFFFFL && v != Integer.MAX_VALUE;
    }

    /** validLong() plus the per-RAT upper bound of the cell identity field. */
    static boolean validCellId(long v, long max) {
        return validLong(v) && v <= max;
    }

    /** Fills the fields that only exist on the cell identity objects. */
    private static void applyIdentity(Context ctx, Slot s, CellInfo ci) {
        if (ci instanceof CellInfoLte) {
            CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
            CellSignalStrengthLte ss = ((CellInfoLte) ci).getCellSignalStrength();
            if (id != null) {
                s.tac = valid(id.getTac(), 65535) ? id.getTac() : NA;
                if (Build.VERSION.SDK_INT >= 28) {
                    int bw = id.getBandwidth();
                    s.bandwidthKhz = bw > 0 ? bw : NA;
                    String mcc = id.getMccString();
                    String mnc = id.getMncString();
                    if (mcc != null && mcc.length() > 0) {
                        s.mcc = mcc;
                    }
                    if (mnc != null && mnc.length() > 0) {
                        s.mnc = mnc;
                    }
                }
            }
            if (ss != null) {
                s.rssi = lteRssi(ss);
                s.level = ss.getLevel();
                int ta = ss.getTimingAdvance();
                s.ta = valid(ta, Integer.MAX_VALUE) ? ta : NA;
            }
            s.cellType = "LTE";
            if (s.arfcn != NA) {
                Arfcn.Info info = Arfcn.lte(s.arfcn);
                s.dlFreq = info.ok ? info.dl : 0;
                // An unlisted/invalid EARFCN (info.ok == false) must not claim a known
                // duplex mode; the old unconditional duplexKnown=true made callers show
                // a guessed uplink for bands the table does not know.
                s.tdd = info.ok && info.tdd;
                s.duplexKnown = info.ok && info.duplexKnown;
            }
        } else if (Build.VERSION.SDK_INT >= 29 && ci instanceof android.telephony.CellInfoNr) {
            CellInfoNrHolder.fill(s, ci);
        }
    }

    /** Keeps the API-29 NR types out of the class verifier on older devices. */
    private static final class CellInfoNrHolder {
        static void fill(Slot s, CellInfo ci) {
            android.telephony.CellInfoNr c = (android.telephony.CellInfoNr) ci;
            android.telephony.CellIdentityNr id = (android.telephony.CellIdentityNr) c.getCellIdentity();
            android.telephony.CellSignalStrengthNr ss = (android.telephony.CellSignalStrengthNr) c.getCellSignalStrength();
            if (id != null) {
                s.tac = valid(id.getTac(), 65535) ? id.getTac() : NA;
                String mcc = id.getMccString();
                String mnc = id.getMncString();
                if (mcc != null && mcc.length() > 0) {
                    s.mcc = mcc;
                }
                if (mnc != null && mnc.length() > 0) {
                    s.mnc = mnc;
                }
            }
            if (ss != null) {
                s.level = ss.getLevel();
            }
            s.cellType = "NR";
            if (s.arfcn != NA) {
                Arfcn.Info info = Arfcn.nr(s.arfcn);
                s.dlFreq = info.dl;
                s.tdd = info.tdd;
                s.duplexKnown = info.duplexKnown;
            }
        }
    }

    static String hex(long v) {
        return "0x" + Long.toHexString(v).toUpperCase();
    }

    // ---- metric naming: NR uses the SS- prefixed measurements (TS 38.215) ----

    static boolean isNr(String tech) {
        return tech != null && tech.contains("NR");
    }

    static boolean isLegacy(String tech) {
        return "GSM".equals(tech) || "WCDMA".equals(tech) || "CDMA".equals(tech);
    }

    static String labelRsrp(String tech) {
        if (isNr(tech)) {
            return "SS-RSRP";
        }
        return isLegacy(tech) ? "RSSI" : "RSRP";
    }

    static String labelRsrq(String tech) {
        if (isNr(tech)) {
            return "SS-RSRQ";
        }
        return isLegacy(tech) ? "RXQUAL" : "RSRQ";
    }

    static String labelSinr(String tech) {
        if (isNr(tech)) {
            return "SS-SINR";
        }
        return isLegacy(tech) ? "ECIO" : "SINR";
    }

    static String signalLabel(String tech) {
        return labelRsrp(tech);
    }

    /**
     * Raw per-subscription diagnostic dump. Used by the "诊断信息" export so dual-SIM
     * issues can be analysed without knowing the ROM's quirks in advance.
     */
    static String diagnose(Context ctx) {
        return diagnose(ctx, false);
    }

    static String diagnose(Context ctx, boolean perSub) {
        StringBuilder sb = new StringBuilder();
        sb.append("model=").append(Build.MODEL).append(" brand=").append(Build.BRAND)
                .append(" android=").append(Build.VERSION.RELEASE)
                .append(" sdk=").append(Build.VERSION.SDK_INT).append('\n');
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        sb.append("phoneCount=");
        try {
            sb.append(tm == null ? "?" : String.valueOf(tm.getPhoneCount()));
        } catch (Exception e) {
            sb.append('?');
        }
        sb.append(" simState=").append(tm == null ? "?" : String.valueOf(tm.getSimState()))
                .append('\n');
        if (tm != null) {
            sb.append("defaultTm: netType=").append(safeNetType(tm))
                    .append(" operator=").append(nz(safeOp(tm)))
                    .append('\n');
        }
        sb.append("---- subscriptions ----\n");
        List<SubscriptionInfo> subs = activeSubs(ctx);
        if (subs.isEmpty()) {
            sb.append("(none or permission denied)\n");
        }
        for (SubscriptionInfo si : subs) {
            sb.append("subId=").append(si.getSubscriptionId())
                    .append(" slot=").append(si.getSimSlotIndex())
                    .append(" carrier=").append(si.getCarrierName())
                    .append(" mcc/mnc=").append(si.getMcc()).append('/').append(si.getMnc())
                    .append('\n');
            try {
                TelephonyManager sub = tm.createForSubscriptionId(si.getSubscriptionId());
                if (sub == null) {
                    continue;
                }
                sb.append("  netType=").append(safeNetType(sub))
                        .append(" operator=").append(nz(safeOp(sub)))
                        .append(" simOperator=").append(nz(sub.getSimOperatorName()))
                        .append('\n');
                List<CellInfo> infos = sub.getAllCellInfo();
                sb.append("  cellInfo=").append(infos == null ? "null"
                        : String.valueOf(infos.size())).append('\n');
                if (infos != null) {
                    for (CellInfo ci : infos) {
                        Neighbor n = describe(ci);
                        sb.append("    ").append(ci.getClass().getSimpleName())
                                .append(" registered=").append(ci.isRegistered());
                        if (n != null) {
                            sb.append(" tech=").append(n.tech)
                                    .append(" pci=").append(n.pci)
                                    .append(" arfcn=").append(n.arfcn)
                                    .append(" ci=").append(n.cellId)
                                    .append(" rsrp=").append(n.rsrp);
                        }
                        sb.append(" plmn=").append(nz(plmnOf(ci))).append('\n');
                    }
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    android.telephony.SignalStrength ss = sub.getSignalStrength();
                    sb.append("  signalStrength=").append(ss == null ? "null" : ss.toString())
                            .append('\n');
                }
            } catch (Exception e) {
                sb.append("  ERR ").append(e).append('\n');
            }
        }
        sb.append("perSubStatus=").append(perSubStatus).append('\n');
        sb.append("slotMap=").append(SlotMap.describe()).append('\n');
        sb.append("---- parsed slots ----\n");
        for (Slot s : read(ctx, perSub)) {
            sb.append("slot=").append(s.slotIndex).append(" sub=").append(s.subId)
                    .append(" hasCell=").append(s.hasCell).append(" signalOnly=")
                    .append(s.signalOnly).append(" inferred=").append(s.inferred)
                    .append(" subSignal=").append(s.subSignal)
                    .append(" perSub=").append(s.perSubCells)
                    .append(" plmnMismatch=").append(s.plmnMismatch)
                    .append(" tech=").append(s.tech).append(" pci=").append(s.pci)
                    .append(" arfcn=").append(s.arfcn).append(" ci=").append(s.cellId)
                    .append(" rsrp=").append(s.rsrp).append('\n');
        }
        return sb.toString();
    }

    private static String safeNetType(TelephonyManager t) {
        try {
            return netTypeName(t.getDataNetworkType());
        } catch (Exception e) {
            return "?";
        }
    }

    private static String safeOp(TelephonyManager t) {
        try {
            return t.getNetworkOperatorName();
        } catch (Exception e) {
            return "?";
        }
    }

    private static String plmnOf(CellInfo ci) {
        if (Build.VERSION.SDK_INT < 28) {
            return "";
        }
        try {
            if (ci instanceof CellInfoLte) {
                CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
                return id == null || id.getMccString() == null ? ""
                        : id.getMccString() + id.getMncString();
            }
            if (Build.VERSION.SDK_INT >= 29
                    && ci instanceof android.telephony.CellInfoNr) {
                android.telephony.CellIdentityNr id =
                        (android.telephony.CellIdentityNr) ((android.telephony.CellInfoNr) ci)
                                .getCellIdentity();
                return id == null || id.getMccString() == null ? ""
                        : id.getMccString() + id.getMncString();
            }
            if (ci instanceof CellInfoWcdma) {
                CellIdentityWcdma id = ((CellInfoWcdma) ci).getCellIdentity();
                return id == null || id.getMccString() == null ? ""
                        : id.getMccString() + id.getMncString();
            }
            if (ci instanceof CellInfoGsm) {
                CellIdentityGsm id = ((CellInfoGsm) ci).getCellIdentity();
                return id == null || id.getMccString() == null ? ""
                        : id.getMccString() + id.getMncString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }
}
