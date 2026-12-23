package com.xinhaoshaobin.app.publicedition;

import android.telephony.CellInfo;
import android.telephony.SignalStrength;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;

import java.util.List;
import java.util.concurrent.Executor;

/** API 31+ TelephonyCallback shell, kept in its own file so older runtimes never load it. */
final class SignalCallback31 {
    interface Sink {
        void onSignal(SignalStrength ss);
        void onCellInfo(List<CellInfo> cellInfo);
    }

    private static final class SignalCallback extends TelephonyCallback
            implements TelephonyCallback.SignalStrengthsListener {
        final Sink sink;
        SignalCallback(Sink sink) { this.sink = sink; }
        @Override public void onSignalStrengthsChanged(SignalStrength signalStrength) {
            sink.onSignal(signalStrength);
        }
    }

    private static final class CellInfoCallback extends TelephonyCallback
            implements TelephonyCallback.CellInfoListener {
        final Sink sink;
        CellInfoCallback(Sink sink) { this.sink = sink; }
        @Override public void onCellInfoChanged(List<CellInfo> cellInfo) {
            sink.onCellInfo(cellInfo);
        }
    }

    static Object registerSignal(TelephonyManager tm, Executor executor, Sink sink) {
        SignalCallback cb = new SignalCallback(sink);
        tm.registerTelephonyCallback(executor, cb);
        return cb;
    }

    static Object registerCellInfo(TelephonyManager tm, Executor executor, Sink sink) {
        CellInfoCallback cb = new CellInfoCallback(sink);
        tm.registerTelephonyCallback(executor, cb);
        return cb;
    }

    static void unregister(TelephonyManager tm, Object cb) {
        if (tm != null && cb instanceof TelephonyCallback) {
            tm.unregisterTelephonyCallback((TelephonyCallback) cb);
        }
    }
}
