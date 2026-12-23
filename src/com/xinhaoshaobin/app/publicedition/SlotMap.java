package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stable subId -> SIM slot mapping.
 *
 * {@code SubscriptionInfo.getSimSlotIndex()} is not trustworthy while the subscription
 * database is being refreshed: it can return -1, a duplicate index, or report the only
 * currently-visible SIM as slot 0. Sorting/using that value directly made the two SIM
 * pages swap content for a frame ("卡 1 闪一下卡 2 的信息"), and pinning it too eagerly
 * could permanently swap them.
 *
 * Rules:
 * <ul>
 *   <li>a mapping is learned only when every physical SIM is present (so a transient
 *       single-SIM read cannot teach the wrong slot)</li>
 *   <li>once learned it is persisted, so an app restart does not re-learn during a glitch</li>
 *   <li>if only one SIM stays visible for several reads (single-SIM phone), it is accepted
 *       after a short grace period instead of showing an empty page forever</li>
 *   <li>a subscription id that has left the active list is dropped, so replacing a SIM
 *       (new subId in the same physical slot) cannot be blocked forever by the old map</li>
 * </ul>
 */
final class SlotMap {

    private static final String PREFS = "signalscope";
    private static final String KEY = "slotmap_v2";
    private static final int MAX_SLOTS = 2;
    private static final int PARTIAL_GRACE = 3;

    private static final Map<Integer, Integer> SUB_TO_SLOT = new LinkedHashMap<>();
    private static boolean loaded;
    private static int partialStreak;

    private SlotMap() {
    }

    /**
     * Drops mappings for subscription ids that are no longer active. A SIM replacement keeps
     * the same physical slot but gets a new subscription id; without this cleanup the old
     * subId still owns the slot and every read of the new subscription is skipped forever.
     *
     * @return true when at least one stale entry was removed
     */
    static boolean retainActive(Map<Integer, Integer> map, Collection<Integer> activeSubIds) {
        boolean changed = false;
        Iterator<Map.Entry<Integer, Integer>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            if (!activeSubIds.contains(it.next().getKey())) {
                it.remove();
                changed = true;
            }
        }
        return changed;
    }

    /** Context-aware variant used by CellReader before resolving the active subscriptions. */
    static synchronized void retainActive(Context c, Collection<Integer> activeSubIds) {
        load(c);
        if (retainActive(SUB_TO_SLOT, activeSubIds)) {
            partialStreak = 0;
            save(c);
        }
    }

    private static synchronized void load(Context c) {
        if (loaded) {
            return;
        }
        loaded = true;
        try {
            SharedPreferences sp = c.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String s = sp.getString(KEY, "");
            for (String part : s.split(",")) {
                String[] kv = part.split(":");
                if (kv.length == 2) {
                    SUB_TO_SLOT.put(Integer.parseInt(kv[0]), Integer.parseInt(kv[1]));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static synchronized void save(Context c) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<Integer, Integer> e : SUB_TO_SLOT.entrySet()) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(e.getKey()).append(':').append(e.getValue());
            }
            c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY, sb.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * @param activeCount how many subscriptions this read returned
     * @param phoneCount  TelephonyManager.getPhoneCount()
     * @return slot index, or -1 when it must not be decided yet (caller skips this SIM)
     */
    static synchronized int resolve(Context c, int subId, int reportedIndex,
                                    int activeCount, int phoneCount) {
        load(c);
        int[] streak = {partialStreak};
        int slot = decide(subId, reportedIndex, activeCount, phoneCount, SUB_TO_SLOT, streak);
        partialStreak = streak[0];
        if (slot >= 0 && !SUB_TO_SLOT.containsKey(subId)) {
            SUB_TO_SLOT.put(subId, slot);
        }
        if (slot >= 0 && (activeCount >= Math.min(Math.max(phoneCount, 1), MAX_SLOTS)
                || partialStreak == 0)) {
            save(c);
        }
        return slot;
    }

    /**
     * Pure decision logic (no Android dependency) so it can be unit tested.
     *
     * @param map    current subId -> slot assignments
     * @param streak single-element counter for the "only one SIM visible" grace period
     * @return chosen slot, or -1 to skip this SIM for now
     */
    static int decide(int subId, int reportedIndex, int activeCount, int phoneCount,
                      Map<Integer, Integer> map, int[] streak) {
        Integer known = map.get(subId);
        if (known != null) {
            return known;
        }
        boolean usable = reportedIndex >= 0 && reportedIndex < MAX_SLOTS
                && !map.containsValue(reportedIndex);
        if (!usable) {
            return -1;
        }
        int expected = Math.min(Math.max(phoneCount, 1), MAX_SLOTS);
        if (activeCount >= expected) {
            streak[0] = 0;
            map.put(subId, reportedIndex);
            return reportedIndex;
        }
        if (++streak[0] >= PARTIAL_GRACE) {
            streak[0] = 0;
            map.put(subId, reportedIndex);
            return reportedIndex;
        }
        return -1;
    }

    /** Existing mapping only (used by the signal watcher, which must not create one). */
    static synchronized int slotOf(Context c, int subId) {
        load(c);
        Integer v = SUB_TO_SLOT.get(subId);
        return v == null ? -1 : v;
    }

    static synchronized String describe() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : SUB_TO_SLOT.entrySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("sub").append(e.getKey()).append("->slot").append(e.getValue());
        }
        return sb.length() == 0 ? "(empty)" : sb.toString();
    }

    static synchronized void clear() {
        SUB_TO_SLOT.clear();
        partialStreak = 0;
        loaded = false;
    }
}
