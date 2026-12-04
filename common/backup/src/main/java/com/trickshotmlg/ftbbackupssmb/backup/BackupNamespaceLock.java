package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.util.Locale;

/** Fixed striped in-process coordination for publication/registration/retention in one remote namespace. */
public final class BackupNamespaceLock {
    private static final Object[] LOCKS = new Object[128];
    static { for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object(); }
    private BackupNamespaceLock() { }
    public static Object lockFor(RemotePath directory) {
        String key = directory.toString().toLowerCase(Locale.ROOT).replaceAll("[ .]+$", "");
        return LOCKS[Math.floorMod(key.hashCode(), LOCKS.length)];
    }
}
