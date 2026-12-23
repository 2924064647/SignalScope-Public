package com.xinhaoshaobin.app.publicedition;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lets the user pick a file that was copied into the app's external files dir
 * (Android/data/com.xinhaoshaobin.app.publicedition/files). Handy when the system document
 * picker is not available or for quick field tests.
 */
final class LocalPicker {

    interface Pick {
        void onPick(File file);
    }

    private LocalPicker() {
    }

    static File dir(Activity a) {
        File d = a.getExternalFilesDir(null);
        if (d == null) {
            d = a.getFilesDir();
        }
        return d;
    }

    static void show(Activity a, String[] exts, String title, Pick cb) {
        File dir = dir(a);
        File[] all = dir.listFiles();
        final List<File> files = new ArrayList<>();
        if (all != null) {
            for (File f : all) {
                if (!f.isFile()) {
                    continue;
                }
                String n = f.getName().toLowerCase(Locale.US);
                for (String e : exts) {
                    if (n.endsWith(e.toLowerCase(Locale.US))) {
                        files.add(f);
                        break;
                    }
                }
            }
        }
        if (files.isEmpty()) {
            Toast.makeText(a, "\u76ee\u5f55\u4e2d\u6ca1\u6709\u53ef\u7528\u6587\u4ef6\uff1a"
                    + dir.getAbsolutePath(), Toast.LENGTH_LONG).show();
            return;
        }
        String[] names = new String[files.size()];
        for (int i = 0; i < files.size(); i++) {
            names[i] = files.get(i).getName();
        }
        new AlertDialog.Builder(a)
                .setTitle(title)
                .setItems(names, (d, which) -> cb.onPick(files.get(which)))
                .setNegativeButton("\u53d6\u6d88", null)
                .show();
    }
}
