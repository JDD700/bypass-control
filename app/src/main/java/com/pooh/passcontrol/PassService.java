package com.pooh.passcontrol;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.RemoteViews;

import java.util.Calendar;

/**
 * Automation core. Primary trigger is ACTION_BATTERY_CHANGED (event-driven), plus:
 *  - a 5-minute Handler watchdog WHILE PLUGGED (re-asserts bypass if firmware reset it,
 *    e.g. screen-off, and monitors for bypass dropouts);
 *  - window-edge alarms at the next Active-duration start/end that re-trigger evaluation;
 *  - a 15-minute RTC_WAKEUP recheck alarm chain while bypass is ON and plugged in, so a
 *    missed or deferred edge alarm cannot leave bypass stuck ON in deep sleep;
 *  - an Auto-mode OFF effect check: after a verified wired Auto OFF write, verifies the
 *    battery is actually charging (charge counter gain, level rise, or positive current);
 *    if flat in deep sleep, runs a 1 -> 6s -> 0 toggle pulse under a PARTIAL_WAKE_LOCK
 *    (never wakes the screen), retries at +90 s and +3 min, then arms a one-shot
 *    ACTION_USER_PRESENT fallback;
 *  - current-first ON-side dropout detection (with a 90 s startup settle grace and 45 s
 *    sustained current check) and a bounded 0 -> 4s -> 1 toggle recovery sequence, gated
 *    off on wireless-only chargers (where USB-PD pass_through cannot hold).
 *
 * Rule priority while plugged in (highest first):
 *  1. HARD CAP (Pc.capPct, 80-95%, default 95%), only while Pc.capEnabled (default ON):
 *     at >= capPct bypass is forced ON and latched until <= capRelease (capPct - 2),
 *     overriding Off mode, the window, and the charge threshold. While active on a wired
 *     charger, it gets the same recheck chain, dropout detection, and toggle recovery as
 *     Auto ON so hardware dropouts cannot silently charge past the cap.
 *  2. Off mode enforcement (master == false): any pass_through == 1 observed below the
 *     cap is written back to 0.
 *  3. Window: outside it, pass_through is forced 0 (normal charging).
 *  4. Charge threshold (pref "holdPct"): inside the window, below it the phone charges
 *     (bypass OFF); at or above it, bypass ON. Hard floor: never ON below 25%.
 * The unplug safety reset runs before all of this, regardless of mode (and clears the
 * hard-cap latch).
 */
public class PassService extends Service {
    private static final String CHANNEL = "passcontrol";
    private static final int NOTIF_ID = 1;
    private static final String CHANNEL_WARN = "passcontrol_warn";
    private static final int WARN_NOTIF_ID = 2;
    private static final String ACTION_EDGE = "com.pooh.passcontrol.EDGE";
    /** Independent 15-min RTC_WAKEUP backup while plugged + bypass ON so a
     *  missed or deferred window-edge alarm in deep sleep is bounded. */
    private static final String ACTION_RECHECK = "com.pooh.passcontrol.RECHECK";
    private static final int REQ_RECHECK = 2003;
    private static final long RECHECK_MS = 15 * 60 * 1000L;
    /** Effect check: after a verified wired Auto-mode OFF write, confirms
     *  charging actually resumed; retries via 1 -> 6s -> 0 toggle pulses
     *  under a partial wake lock, then a one-shot USER_PRESENT fallback. */
    private static final String ACTION_FXCHECK = "com.pooh.passcontrol.FXCHECK";
    private static final int REQ_FX = 2004;
    private static final long FX_MS = 4 * 60 * 1000L;
    private static final long FX_MIN_GAIN_UAH = 5000L;
    /** Current-first ON-side dropout detection & bounded toggle recovery. */
    private static final long ON_DROP_UAH = 25000L;
    private static final int ON_DROP_UA = 200000;
    private static final long ON_SETTLE_MS = 90 * 1000L;
    private static final long ON_DROP_SUSTAIN_MS = 45 * 1000L;
    private static final int ON_FIX_MAX = 3;
    private static final long ON_FIX_GAP_MS = 3 * 60 * 1000L;

    /** Notification toggle action: flips Auto <-> Off. */
    private static final String ACTION_NOTIF_TOGGLE = "com.pooh.passcontrol.NOTIF_TOGGLE";
    /** Poke extra: triggered by a config change (slider drag end, mode or cap switch). */
    static final String EXTRA_FRESH = "com.pooh.passcontrol.FRESH";
    /** Poke extra: MainActivity synchronously wrote pass_through=1, so reset
     *  the ON-episode baseline and 90 s settle grace cleanly. */
    static final String EXTRA_RESET_ON = "com.pooh.passcontrol.RESET_ON";
    private static final long WATCHDOG_MS = 5 * 60 * 1000L;

    private String stateText = "starting";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean watchdogActive = false;
    private int lastPlugged = 0;

    // ON-episode dropout tracking
    private int onBaselineLevel = -1;
    private long onChargeBaselineUah = -1;
    private long onAssertedAt = 0L;
    private boolean onSettled = false;
    private int onPosCurrentSamples = 0;
    private long onPosCurrentSince = 0L;
    private int onFixAttempts = 0;
    private long onFixLastAt = 0L;

    // Correction sequence guards & partial wake lock (never wakes screen)
    private volatile boolean onFixRunning = false;
    private volatile boolean offPulseRunning = false;
    private volatile boolean destroyed = false;
    private final Object seqWakeLockSync = new Object();
    private PowerManager.WakeLock seqWakeLock;

    // Notification & alarm throttling
    private long recheckArmedForMs = 0L;
    private String lastNotifSig = null;
    private boolean notifOn = false;
    private boolean notifFail = false;
    private String activeWarningKey = null;

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) evaluate(sticky, "watchdog", false);
            if (lastPlugged != 0) {
                handler.postDelayed(this, WATCHDOG_MS);
            } else {
                watchdogActive = false;
            }
        }
    };

    private final BroadcastReceiver battReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent i) { evaluate(i, "event", false); }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannels();
        startFg("starting");
        Intent sticky = registerReceiver(battReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky != null) evaluate(sticky, "start", false);
        if (fxPrefs().getBoolean("awaitUser", false)) registerUserPresent();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startFg(stateText);
        boolean fresh = intent != null && intent.getBooleanExtra(EXTRA_FRESH, false);
        if (intent != null && intent.getBooleanExtra(EXTRA_RESET_ON, false)) {
            resetOnTracking();
        }
        if (intent != null && ACTION_NOTIF_TOGGLE.equals(intent.getAction())) {
            fresh = handleNotifToggle() || fresh;
        }
        scheduleWindowAlarms(); // covers boot, config change, and post-alarm recompute
        boolean fromAlarm = intent != null && ACTION_EDGE.equals(intent.getAction());
        boolean fromRecheck = intent != null && ACTION_RECHECK.equals(intent.getAction());
        if (fromAlarm) Pc.log(this, "Window-edge alarm fired - re-evaluating");
        if (fromRecheck) {
            recheckArmedForMs = 0L;
            Pc.log(this, "Recheck alarm fired - re-evaluating");
        }
        boolean fromFx = intent != null && ACTION_FXCHECK.equals(intent.getAction());
        if (fromFx) {
            Pc.log(this, "Effect-check alarm fired");
            checkEffect();
        }
        Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky != null) {
            evaluate(sticky, fromAlarm ? "alarm" : fromRecheck ? "recheck" : "start", fresh);
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        destroyed = true;
        handler.removeCallbacks(watchdog);
        cancelRecheck();
        watchdogActive = false;
        unregisterUserPresent();
        releaseSeqWake(null);
        try { unregisterReceiver(battReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    /** Notification toggle: flips Auto <-> Off. When switching to Off while
     *  the hard cap is actively engaged, keeps bypass ON instead of thrashing
     *  pass_through 0 -> 1. Returns true when entering Auto (fresh eval). */
    private boolean handleNotifToggle() {
        lastNotifSig = null; // force button-label refresh even if state text is unchanged
        if (Pc.MODE_AUTO.equals(Pc.mode(this))) {
            Pc.setMode(this, Pc.MODE_OFF);
            clearFxCheck();
            Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                int plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                int lvl = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int level = (lvl >= 0 && scale > 0) ? Math.round(lvl * 100f / scale) : -1;
                if (plugged != 0 && level >= 0 && Pc.capWantsOn(this, level, true)) {
                    Pc.log(this, "Notification toggle: Off (hard cap " + Pc.capPct(this)
                            + "% active - keeping bypass ON)");
                    return false;
                }
            }
            Pc.WriteResult r = Pc.write(this, 0);
            String msg = r.verified(0)
                    ? "Notification toggle: Off - bypass forced OFF VERIFIED readback=0"
                    : "Notification toggle: Off - bypass forced OFF WRITE FAILED readback=" + r.readback
                            + (r.error != null ? " err=" + r.error : "");
            Pc.log(this, msg);
            if (r.verified(0)) {
                clearWarning();
                cancelRecheck();
                resetOnTracking();
            } else {
                postWarning(msg, "WRITE FAILED->0");
            }
            return false;
        }
        Pc.setMode(this, Pc.MODE_AUTO);
        Pc.log(this, "Notification toggle: Auto");
        return true;
    }

    // ---------- plugged watchdog ----------

    private void syncWatchdog(int plugged) {
        lastPlugged = plugged;
        if (plugged != 0 && !watchdogActive) {
            watchdogActive = true;
            handler.postDelayed(watchdog, WATCHDOG_MS);
        } else if (plugged == 0 && watchdogActive) {
            watchdogActive = false;
            handler.removeCallbacks(watchdog);
        }
    }

    // ---------- window-edge alarms ----------

    private long nextBoundaryMillis(int minutesOfDay) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, minutesOfDay / 60);
        c.set(Calendar.MINUTE, minutesOfDay % 60);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1);
        return c.getTimeInMillis();
    }

    private PendingIntent edgeIntent(int requestCode) {
        Intent i = new Intent(this, PassService.class).setAction(ACTION_EDGE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= 26) return PendingIntent.getForegroundService(this, requestCode, i, flags);
        return PendingIntent.getService(this, requestCode, i, flags);
    }

    private void scheduleOne(AlarmManager am, long atMillis, PendingIntent pi) {
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
                } catch (SecurityException se) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
                }
            } else {
                am.set(AlarmManager.RTC_WAKEUP, atMillis, pi);
            }
        } catch (SecurityException se) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi); } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    private void scheduleWindowAlarms() {
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am == null) return;
        if (!Pc.schedEnabled(this) || Pc.startMin(this) == Pc.endMin(this)) {
            try { am.cancel(edgeIntent(2001)); } catch (Exception ignored) {}
            try { am.cancel(edgeIntent(2002)); } catch (Exception ignored) {}
            return;
        }
        scheduleOne(am, nextBoundaryMillis(Pc.startMin(this)), edgeIntent(2001));
        scheduleOne(am, nextBoundaryMillis(Pc.endMin(this)), edgeIntent(2002));
    }

    // ---------- recheck alarm ----------

    private PendingIntent recheckIntent() {
        Intent i = new Intent(this, PassService.class).setAction(ACTION_RECHECK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= 26) return PendingIntent.getForegroundService(this, REQ_RECHECK, i, flags);
        return PendingIntent.getService(this, REQ_RECHECK, i, flags);
    }

    /** Arm the next 15-min wakeup recheck while plugged + bypass ON, throttled
     *  so frequent battery broadcasts don't rewrite AlarmManager repeatedly. */
    private void armRecheck() {
        long now = System.currentTimeMillis();
        if (recheckArmedForMs > now + RECHECK_MS / 2) return;
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am == null) return;
        long target = now + RECHECK_MS;
        recheckArmedForMs = target;
        scheduleOne(am, target, recheckIntent());
    }

    private void cancelRecheck() {
        recheckArmedForMs = 0L;
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am == null) return;
        try { am.cancel(recheckIntent()); } catch (Exception ignored) {}
    }

    // ---------- battery telemetry & partial wake lock ----------

    private SharedPreferences fxPrefs() {
        return getSharedPreferences("fxcheck", Context.MODE_PRIVATE);
    }

    private long chargeCounterUah() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm == null) return -1;
            int v = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
            return v == Integer.MIN_VALUE ? -1 : v;
        } catch (Exception e) { return -1; }
    }

    /** Battery average current in uA (positive = charging, negative/near-zero =
     *  bypass holding or discharging). MIN_VALUE when unavailable. */
    private int currentAvgUa() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm == null) return Integer.MIN_VALUE;
            return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
        } catch (Exception e) { return Integer.MIN_VALUE; }
    }

    private int currentNowUa() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm == null) return Integer.MIN_VALUE;
            return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        } catch (Exception e) { return Integer.MIN_VALUE; }
    }

    /** Hold the CPU (never the screen) across a correction toggle sequence. */
    private PowerManager.WakeLock acquireSeqWake(long ms) {
        synchronized (seqWakeLockSync) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm == null) return null;
                if (seqWakeLock != null && seqWakeLock.isHeld()) seqWakeLock.release();
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BypassControl:seq");
                wl.setReferenceCounted(false);
                wl.acquire(ms);
                seqWakeLock = wl;
                return wl;
            } catch (Exception e) {
                Pc.log(this, "Seq wake lock failed: " + e);
                return null;
            }
        }
    }

    private void releaseSeqWake(PowerManager.WakeLock wl) {
        synchronized (seqWakeLockSync) {
            PowerManager.WakeLock target = (wl != null) ? wl : seqWakeLock;
            try { if (target != null && target.isHeld()) target.release(); }
            catch (Exception ignored) {}
            if (target == seqWakeLock) seqWakeLock = null;
        }
    }

    /** Log a compact charging-state snapshot for diagnosing dropouts/FX events. */
    private void logTelemetry(String tag) {
        try {
            Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            Integer cur = Pc.read(this);
            StringBuilder sb = new StringBuilder("Telemetry[").append(tag).append("]: pt=")
                    .append(cur == null ? "unset" : String.valueOf(cur));
            sb.append(" cc=").append(chargeCounterUah()).append("uAh");
            sb.append(" curNow=").append(currentNowUa()).append("uA");
            sb.append(" curAvg=").append(currentAvgUa()).append("uA");
            if (sticky != null) {
                sb.append(" level=").append(sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1));
                sb.append(" status=").append(sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1));
                sb.append(" volt=").append(sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)).append("mV");
                sb.append(" temp=").append(sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1));
                sb.append(" plugged=").append(sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1));
                int ca = sticky.getIntExtra("current_avg", Integer.MIN_VALUE);
                if (ca != Integer.MIN_VALUE) sb.append(" sCurAvg=").append(ca);
                if (sticky.hasExtra("hvc")) sb.append(" hvc=").append(sticky.getBooleanExtra("hvc", false));
                int ct = sticky.getIntExtra("charge_type", Integer.MIN_VALUE);
                if (ct != Integer.MIN_VALUE) sb.append(" chgType=").append(ct);
                int cht = sticky.getIntExtra("charger_type", Integer.MIN_VALUE);
                if (cht != Integer.MIN_VALUE) sb.append(" chrType=").append(cht);
                int ce = sticky.getIntExtra("current_event", Integer.MIN_VALUE);
                if (ce != Integer.MIN_VALUE) sb.append(" curEvt=0x").append(Integer.toHexString(ce));
            }
            Pc.log(this, sb.toString());
        } catch (Exception ignored) {}
    }

    // ---------- effect check (wired Auto OFF writes only) ----------

    private PendingIntent fxIntent() {
        Intent i = new Intent(this, PassService.class).setAction(ACTION_FXCHECK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= 26) return PendingIntent.getForegroundService(this, REQ_FX, i, flags);
        return PendingIntent.getService(this, REQ_FX, i, flags);
    }

    private void armFxCheck(int level) {
        fxPrefs().edit()
                .putBoolean("pending", true)
                .putLong("counter", chargeCounterUah())
                .putInt("level", level)
                .putInt("attempts", 0)
                .apply();
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am != null) scheduleOne(am, System.currentTimeMillis() + FX_MS, fxIntent());
        Pc.log(this, "Effect check armed - will verify charging resumed");
    }

    private void clearFxCheck() {
        boolean wasPending = fxPrefs().getBoolean("pending", false);
        boolean wasAwait = fxPrefs().getBoolean("awaitUser", false);
        if (!wasPending && !wasAwait) return;
        fxPrefs().edit().putBoolean("pending", false).putBoolean("awaitUser", false).apply();
        unregisterUserPresent();
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am != null) try { am.cancel(fxIntent()); } catch (Exception ignored) {}
    }

    /** Verify the battery is actually charging after an Auto OFF write. In deep
     *  sleep, a verified pass_through=0 write can occasionally fail to engage
     *  hardware charging until pulsed 1 -> 6s -> 0 (or unlocked). */
    private void checkEffect() {
        SharedPreferences p = fxPrefs();
        if (!p.getBoolean("pending", false)) return;
        Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky == null) return;
        int plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int levelRaw = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (plugged == 0 || isWirelessOnly(plugged) || levelRaw < 0 || scale <= 0) {
            clearFxCheck();
            return;
        }
        int level = Math.round(levelRaw * 100f / scale);
        if (!Pc.master(this) || level >= 99 || wantsBypassOnNow()) {
            clearFxCheck();
            return;
        }
        Integer cur = Pc.read(this);
        if (cur != null && cur == 1) {
            clearFxCheck();
            return;
        }
        long base = p.getLong("counter", -1);
        int baseLevel = p.getInt("level", level);
        long now = chargeCounterUah();
        int ca = currentAvgUa();
        boolean charging = (base >= 0 && now >= 0 && now > base + FX_MIN_GAIN_UAH)
                || level > baseLevel
                || (ca != Integer.MIN_VALUE && ca >= 100000);
        if (charging) {
            Pc.log(this, "Effect check OK - battery is charging after OFF (counter "
                    + base + " -> " + now + " uAh, batt " + level + "%, curAvg=" + ca + "uA)");
            clearFxCheck();
            return;
        }
        int attempts = p.getInt("attempts", 0);
        logTelemetry("fx-flat-" + attempts);
        if (attempts >= 2) {
            String w = "Bypass OFF still not in effect after toggle pulses - battery is not charging (charge counter flat); will retry once when unlocked";
            Pc.log(this, w);
            postWarning(w, "FXOFF");
            p.edit().putBoolean("pending", false).putBoolean("awaitUser", true).apply();
            AlarmManager am0 = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am0 != null) try { am0.cancel(fxIntent()); } catch (Exception ignored) {}
            registerUserPresent();
            return;
        }
        Pc.log(this, "Effect check: OFF had NOT taken effect (charge counter flat at "
                + now + " uAh, curAvg=" + ca + "uA) - running toggle pulse 1->0 (attempt "
                + (attempts + 1) + ")");
        runOffPulse();
        p.edit().putLong("counter", chargeCounterUah())
                .putInt("level", level)
                .putInt("attempts", attempts + 1)
                .apply();
        long delay = attempts == 0 ? 90 * 1000L : 3 * 60 * 1000L;
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am != null) scheduleOne(am, System.currentTimeMillis() + delay, fxIntent());
    }

    /** OFF correction: toggle pulse 1 -> 6 s -> 0 under a PARTIAL_WAKE_LOCK
     *  (never turns on the screen). Skips the final 0 only if conditions now
     *  require bypass ON (e.g. hard cap engaged mid-pulse). */
    private void runOffPulse() {
        if (offPulseRunning || onFixRunning) return;
        offPulseRunning = true;
        new Thread(() -> {
            PowerManager.WakeLock wl = acquireSeqWake(60 * 1000L);
            try {
                Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int plugged = sticky != null ? sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) : 0;
                if (plugged == 0 || isWirelessOnly(plugged) || !Pc.master(PassService.this) || wantsBypassOnNow()) {
                    Pc.log(PassService.this, "OFF pulse: aborted before write - conditions changed");
                    return;
                }
                Pc.WriteResult r1 = Pc.write(PassService.this, 1);
                Pc.log(PassService.this, "OFF pulse: pass_through=1 readback=" + r1.readback);
                try { Thread.sleep(6000L); } catch (InterruptedException ignored) {}
                if (wantsBypassOnNow()) {
                    Pc.log(PassService.this, "OFF pulse: skipped final 0 - bypass ON is now required");
                    return;
                }
                Pc.WriteResult r0 = Pc.write(PassService.this, 0);
                Pc.log(PassService.this, "OFF pulse: pass_through=0 readback=" + r0.readback
                        + (r0.error != null ? " err=" + r0.error : ""));
                if (!r0.verified(0)) {
                    Pc.WriteResult r0b = Pc.write(PassService.this, 0);
                    Pc.log(PassService.this, "OFF pulse: final rewrite pass_through=0 readback=" + r0b.readback);
                }
            } finally {
                offPulseRunning = false;
                releaseSeqWake(wl);
                if (!destroyed) {
                    handler.post(() -> {
                        if (destroyed) return;
                        Intent st = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                        if (st != null) evaluate(st, "post-off-pulse", false);
                    });
                }
            }
        }).start();
    }

    // ---------- USER_PRESENT one-shot (FX final fallback) ----------

    private boolean userPresentRegistered = false;
    private final BroadcastReceiver userPresentReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent i) {
            unregisterUserPresent();
            fxPrefs().edit().putBoolean("awaitUser", false).apply();
            Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky == null) return;
            int plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int lvl = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int level = (lvl >= 0 && scale > 0) ? Math.round(lvl * 100f / scale) : -1;
            if (plugged == 0 || isWirelessOnly(plugged) || !Pc.master(PassService.this)
                    || level >= 99 || wantsBypassOnNow()) {
                Pc.log(PassService.this, "USER_PRESENT: skipped (plugged=" + plugged
                        + ", auto=" + Pc.master(PassService.this) + ", level=" + level + "%)");
                return;
            }
            Integer cur = Pc.read(PassService.this);
            int ca = currentAvgUa();
            if (cur != null && cur == 0 && (ca == Integer.MIN_VALUE || ca < 100000)) {
                Pc.log(PassService.this, "USER_PRESENT: OFF still unapplied at unlock - running one toggle pulse");
                logTelemetry("user-present");
                runOffPulse();
            } else {
                Pc.log(PassService.this, "USER_PRESENT: charging state OK at unlock (pt=" + cur + ", curAvg=" + ca + "uA)");
                clearWarning();
            }
        }
    };

    private void registerUserPresent() {
        if (userPresentRegistered) return;
        try {
            registerReceiver(userPresentReceiver, new IntentFilter(Intent.ACTION_USER_PRESENT));
            userPresentRegistered = true;
            Pc.log(this, "Effect check: USER_PRESENT one-shot armed");
        } catch (Exception ignored) {}
    }

    private void unregisterUserPresent() {
        if (!userPresentRegistered) return;
        userPresentRegistered = false;
        try { unregisterReceiver(userPresentReceiver); } catch (Exception ignored) {}
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void createChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Bypass Control", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Pass-through automation status");
            nm.createNotificationChannel(ch);
            NotificationChannel warn = new NotificationChannel(CHANNEL_WARN, "Bypass Control warnings", NotificationManager.IMPORTANCE_HIGH);
            warn.setDescription("Bypass not holding, or a pass_through write failed");
            nm.createNotificationChannel(warn);
        }
    }

    private Notification buildNotif(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        boolean auto = Pc.MODE_AUTO.equals(Pc.mode(this));
        Intent toggle = new Intent(this, PassService.class).setAction(ACTION_NOTIF_TOGGLE);
        int tflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) tflags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent tpi = Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, 3001, toggle, tflags)
                : PendingIntent.getService(this, 3001, toggle, tflags);
        int colorInt = notifFail ? 0xFFDC2626 : notifOn ? 0xFF2563EB : 0;
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this))
                .setContentTitle("Bypass Control")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_lock_power_off,
                        auto ? "Turn Off" : "Turn On (Auto)", tpi);
        if (colorInt != 0) {
            b.setColor(colorInt);
            if (Build.VERSION.SDK_INT >= 26) b.setColorized(true);
            // One UI ignores setColorized() on standard notification templates;
            // a solid-background custom content view with DecoratedCustomViewStyle
            // visibly paints the card blue (ON) or red (write fail) while keeping
            // the standard action button row intact.
            if (Build.VERSION.SDK_INT >= 24) {
                RemoteViews rv = coloredSmallView(colorInt, text);
                RemoteViews rvBig = coloredSmallView(colorInt, text);
                b.setCustomContentView(rv);
                b.setCustomBigContentView(rvBig);
                b.setStyle(new Notification.DecoratedCustomViewStyle());
            }
        } else {
            b.setColor(Notification.COLOR_DEFAULT);
        }
        return b.build();
    }

    private RemoteViews coloredSmallView(int colorInt, String text) {
        RemoteViews rv = new RemoteViews(getPackageName(), R.layout.notif_colored_small);
        rv.setInt(R.id.notif_root, "setBackgroundColor", colorInt);
        rv.setTextViewText(R.id.notif_text, text);
        return rv;
    }

    private String notifSignature(String text, int state) {
        return text + "|" + state + "|" + Pc.mode(this);
    }

    private void startFg(String text) {
        stateText = text;
        lastNotifSig = notifSignature(text, notifFail ? 2 : notifOn ? 1 : 0);
        Notification n = buildNotif(text);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    /** Refresh the persistent notification (deduplicated by signature).
     *  state: 0 = off, 1 = bypass on (blue), 2 = write failed (red). */
    private void updateNotif(String text, int state) {
        stateText = text;
        notifOn = state == 1;
        notifFail = state == 2;
        String sig = notifSignature(text, state);
        if (sig.equals(lastNotifSig)) return;
        lastNotifSig = sig;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotif(text));
    }

    // ---------- warning alerts ----------

    private void postWarning(String body, String key) {
        if (key != null && key.equals(activeWarningKey)) return;
        activeWarningKey = key;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        PendingIntent pi = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = (Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_WARN)
                : new Notification.Builder(this))
                .setContentTitle("Bypass Control warning")
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(pi)
                .build();
        nm.notify(WARN_NOTIF_ID, n);
    }

    private void clearWarning() {
        activeWarningKey = null;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(WARN_NOTIF_ID);
    }

    private static boolean isWirelessOnly(int plugged) {
        return (plugged & BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0
                && (plugged & (BatteryManager.BATTERY_PLUGGED_AC
                        | BatteryManager.BATTERY_PLUGGED_USB)) == 0;
    }

    private void resetOnTracking() {
        onBaselineLevel = -1;
        onChargeBaselineUah = -1;
        onAssertedAt = 0L;
        onSettled = false;
        onPosCurrentSamples = 0;
        onPosCurrentSince = 0L;
        onFixAttempts = 0;
        onFixLastAt = 0L;
    }

    private void startOnEpisode(int level) {
        onBaselineLevel = level;
        onChargeBaselineUah = chargeCounterUah();
        onAssertedAt = System.currentTimeMillis();
        onSettled = false;
        onPosCurrentSamples = 0;
        onPosCurrentSince = 0L;
        onFixAttempts = 0;
        onFixLastAt = 0L;
    }

    private void evaluate(Intent i, String source, boolean fresh) {
        if (i == null) return;
        int levelRaw = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (levelRaw < 0 || scale <= 0) return;
        int level = Math.round(levelRaw * 100f / scale);
        syncWatchdog(plugged);

        Integer cur = Pc.read(this);

        if (plugged == 0) {
            // Safety reset: unplug always clears bypass and the hard-cap latch,
            // in Auto AND Off mode. Any warning/recheck/FX condition ends here.
            clearWarning();
            cancelRecheck();
            clearFxCheck();
            Pc.updateCapLatch(this, level, false);
            if (cur != null && cur == 1) {
                doWrite(0, level, "unplugged reset");
            } else {
                resetOnTracking();
                updateNotif("Unplugged · " + level + "%", 0);
            }
            return;
        }

        boolean wired = !isWirelessOnly(plugged);

        // ---- 1. HARD CAP (highest priority while plugged, outranks Off mode
        // and window): never charge above capPct while capEnabled is ON.
        // Latched until <= capRelease (capPct - 2). While engaged on a wired
        // charger, runs the full recheck chain, dropout detection, and toggle
        // recovery so a hardware dropout cannot silently charge past the cap.
        boolean capOn = Pc.updateCapLatch(this, level, true);
        if (capOn) {
            int cap = Pc.capPct(this);
            clearFxCheck();
            if (onFixRunning || offPulseRunning) {
                // Mid-sequence guard: let runOnToggle finish its 0 -> 1 pair,
                // or let runOffPulse notice wantsBypassOnNow() and skip its 0.
                updateNotif("Bypass ON · " + level + "% · cap " + cap + "%", 1);
                return;
            }
            if (level < 25) { // defensive safety floor (capPct is 80-95)
                Pc.log(this, "Refused ON at " + level + "% (< 25% floor)");
                resetOnTracking();
                updateNotif("Bypass OFF · " + level + "% · safety floor", 0);
                return;
            }
            if (cur != null && cur == 1) {
                armRecheck();
                if (!wired) {
                    resetOnTracking();
                    onBaselineLevel = level;
                } else {
                    if (onBaselineLevel < 0) startOnEpisode(level);
                    trackOnBaseline(level);
                }
                updateNotif("Bypass ON · " + level + "% · cap " + cap + "%", 1);
            } else {
                String why = ("watchdog".equals(source) && cur != null && cur == 0)
                        ? "Re-asserted hard cap " + cap + "% (was reset - possibly screen-off)"
                        : "hard cap: never charge above " + cap + "%";
                doWrite(1, level, why, false, true);
            }
            return;
        }

        // ---- 2. Off mode enforcement (authoritative below the hard cap).
        if (!Pc.master(this)) {
            clearWarning();
            clearFxCheck();
            if (cur != null && cur == 1) {
                doWrite(0, level, "mode OFF");
            } else {
                cancelRecheck();
                resetOnTracking();
                updateNotif("Bypass OFF · " + level + "%", 0);
            }
            return;
        }

        if (onFixRunning) {
            // An ON toggle correction is mid-sequence: don't overwrite the 0-gap.
            updateNotif("Bypass ON · " + level + "%", 1);
            return;
        }
        if (offPulseRunning) {
            // An OFF toggle pulse is mid-sequence: don't cut the 1-gap short.
            updateNotif("Bypass OFF · " + level + "%", 0);
            return;
        }

        // ---- 3. Window check (Auto mode).
        Calendar cal = Calendar.getInstance();
        int nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        boolean inActive = Pc.inActiveWindow(this, nowMin);
        int hold = Pc.holdPct(this);

        if (!inActive) {
            if (cur != null && cur == 1) {
                doWrite(0, level, "outside window " + Pc.fmtTime(Pc.startMin(this))
                        + "-" + Pc.fmtTime(Pc.endMin(this)), wired, false);
            } else {
                cancelRecheck();
                resetOnTracking();
                updateNotif("Bypass OFF · " + level + "% · window " + Pc.fmtTime(Pc.startMin(this))
                        + "–" + Pc.fmtTime(Pc.endMin(this)), 0);
            }
            return;
        }

        // ---- 4. Fresh config-change re-evaluation inside the window.
        if (fresh) {
            int desired = (level >= hold) ? 1 : 0;
            if (desired == 1 && level < 25) {
                Pc.log(this, "Refused ON at " + level + "% (< 25% floor)");
                resetOnTracking();
                updateNotif("Bypass OFF · " + level + "% · safety floor", 0);
                return;
            }
            if (cur == null || cur != desired) {
                doWrite(desired, level, desired == 1
                        ? "settings changed: at/above " + hold + "% - not charging"
                        : "settings changed: below " + hold + "% - charging",
                        wired && desired == 0, false);
            } else {
                if (desired == 1) {
                    armRecheck();
                    clearFxCheck();
                    if (onBaselineLevel < 0) startOnEpisode(level);
                } else {
                    cancelRecheck();
                    resetOnTracking();
                }
                updateNotif(desired == 1 ? "Bypass ON · " + level + "%" : "Bypass OFF · " + level + "%", desired);
            }
            return;
        }

        // ---- 5. Normal Auto threshold rule inside the window.
        boolean isOn = cur != null && cur == 1;
        if (level >= hold) {
            if (level < 25) {
                Pc.log(this, "Refused ON at " + level + "% (< 25% floor)");
                resetOnTracking();
                updateNotif("Bypass OFF · " + level + "% · safety floor", 0);
                return;
            }
            if (!isOn) {
                String why = ("watchdog".equals(source) && cur != null && cur == 0)
                        ? "Re-asserted bypass (was reset - possibly screen-off)"
                        : "at/above " + hold + "% - not charging";
                doWrite(1, level, why);
            } else {
                armRecheck();
                // pass_through is a USB-PD feature; skip dropout tracking on
                // wireless-only pads where charging continues by design.
                if (!wired) {
                    resetOnTracking();
                    onBaselineLevel = level;
                } else {
                    trackOnBaseline(level);
                }
                updateNotif("Bypass ON · " + level + "%", 1);
            }
            return;
        }

        if (isOn) {
            doWrite(0, level, "below " + hold + "% - charging", wired, false);
        } else {
            cancelRecheck();
            resetOnTracking();
            updateNotif("Charging to " + hold + "% · " + level + "%", 0);
        }
    }

    /** Current-first ON-side dropout detection (with 90 s settle grace and 45 s
     *  sustained current check) plus % rise/drain backstop and bounded toggle
     *  recovery. Works identically for Auto threshold ON and Hard Cap ON. */
    private void trackOnBaseline(int level) {
        if (onBaselineLevel < 0) {
            startOnEpisode(level);
            return;
        }
        long now = System.currentTimeMillis();
        long cc = chargeCounterUah();
        int ca = currentAvgUa();
        int cn = currentNowUa();
        if (onChargeBaselineUah < 0 && cc >= 0) onChargeBaselineUah = cc;
        if (onAssertedAt == 0L) onAssertedAt = now;

        // Require BOTH CURRENT_AVERAGE and CURRENT_NOW (when readable) > 200 mA
        // so a decaying rolling average never false-fires once current drops.
        boolean chargingNow;
        if (ca != Integer.MIN_VALUE && cn != Integer.MIN_VALUE) {
            chargingNow = ca > ON_DROP_UA && cn > ON_DROP_UA;
        } else if (ca != Integer.MIN_VALUE) {
            chargingNow = ca > ON_DROP_UA;
        } else if (cn != Integer.MIN_VALUE) {
            chargingNow = cn > ON_DROP_UA;
        } else {
            chargingNow = false;
        }

        if (!onSettled) {
            if (!chargingNow) {
                if (cc >= 0) onChargeBaselineUah = cc;
                onPosCurrentSamples = 0;
                onPosCurrentSince = 0L;
            }
            if (now - onAssertedAt < ON_SETTLE_MS) {
                return;
            }
            onSettled = true;
            if (!chargingNow) {
                if (level <= onBaselineLevel + 1) onBaselineLevel = level;
                if (onFixAttempts > 0) {
                    Pc.log(this, "Bypass holding again (curAvg=" + ca + "uA, curNow=" + cn
                            + "uA) - ON episode recovered");
                    onFixAttempts = 0;
                    onFixLastAt = 0L;
                }
                if (Math.abs(level - onBaselineLevel) <= 1) clearWarning();
                return;
            }
        }

        if (chargingNow) {
            if (onPosCurrentSamples == 0) onPosCurrentSince = now;
            onPosCurrentSamples++;
        } else {
            onPosCurrentSamples = 0;
            onPosCurrentSince = 0L;
        }

        boolean ccDropout = onChargeBaselineUah >= 0 && cc >= 0
                && cc - onChargeBaselineUah > ON_DROP_UAH
                && (chargingNow || (ca == Integer.MIN_VALUE && cn == Integer.MIN_VALUE));
        boolean curDropout = onPosCurrentSamples >= 2
                && onPosCurrentSince > 0L
                && now - onPosCurrentSince >= ON_DROP_SUSTAIN_MS;
        boolean holdingNow = !ccDropout && !curDropout && !chargingNow
                && (ca == Integer.MIN_VALUE || ca <= ON_DROP_UA)
                && (cn == Integer.MIN_VALUE || cn <= ON_DROP_UA);
        if (holdingNow) {
            if (cc >= 0) onChargeBaselineUah = cc;
            if (onFixAttempts > 0) {
                Pc.log(this, "Bypass holding again (curAvg=" + ca + "uA, curNow=" + cn
                        + "uA) - ON episode recovered");
                onFixAttempts = 0;
                onFixLastAt = 0L;
            }
        }

        boolean rise = level >= onBaselineLevel + 2;
        if (ccDropout || curDropout || rise) {
            String w;
            if (rise) {
                w = "WARNING: % rose while bypass ON (" + onBaselineLevel + "% -> " + level
                        + "%) - bypass may not hold (screen off?)";
            } else {
                w = "WARNING: charging current while bypass ON (curAvg=" + ca + "uA, curNow=" + cn
                        + "uA, counter +"
                        + (cc >= 0 && onChargeBaselineUah >= 0 ? (cc - onChargeBaselineUah) : -1)
                        + "uAh) - bypass dropped by the hardware";
            }
            Pc.log(this, w);
            postWarning(w, w);
            logTelemetry("on-dropout");
            maybeRunOnToggle();
            if (rise) onBaselineLevel = level;
            if (cc >= 0) onChargeBaselineUah = cc;
            onPosCurrentSamples = 0;
            onPosCurrentSince = 0L;
            return;
        }
        if (holdingNow && Math.abs(level - onBaselineLevel) <= 1) {
            clearWarning();
        }
        if (level <= onBaselineLevel - 3) {
            String w = "WARNING: battery draining while bypass ON (" + onBaselineLevel + "% -> " + level
                    + "%) - charger may not be keeping up, or bypass not holding";
            Pc.log(this, w);
            postWarning(w, w);
            onBaselineLevel = level;
        }
    }

    private void maybeRunOnToggle() {
        if (onFixRunning || offPulseRunning) return;
        if (onFixAttempts >= ON_FIX_MAX) {
            if (onFixAttempts == ON_FIX_MAX) {
                onFixAttempts++;
                Pc.log(this, "ON correction: attempts exhausted (" + ON_FIX_MAX
                        + ") - leaving pass_through=1 set; hardware may still recover");
            }
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (onFixLastAt > 0 && nowMs - onFixLastAt < ON_FIX_GAP_MS) return;
        onFixAttempts++;
        onFixLastAt = nowMs;
        runOnToggle(onFixAttempts);
    }

    /** ON recovery: toggle 0 -> 4 s -> 1 under a PARTIAL_WAKE_LOCK so the
     *  charging stack receives real setting transitions (a same-value 1->1
     *  write is a SettingsProvider no-op). Re-checks stillWantsOn() (including
     *  Hard Cap) before writing 1. */
    private void runOnToggle(final int attempt) {
        onFixRunning = true;
        new Thread(() -> {
            PowerManager.WakeLock wl = acquireSeqWake(120 * 1000L);
            long settledCc = -1;
            try {
                Pc.log(PassService.this, "ON correction (attempt " + attempt + "): toggling pass_through 0 -> 1");
                Pc.WriteResult r0 = Pc.write(PassService.this, 0);
                Pc.log(PassService.this, "ON correction: pass_through=0 readback=" + r0.readback);
                try { Thread.sleep(4000L); } catch (InterruptedException ignored) {}
                if (!stillWantsOn()) {
                    Pc.log(PassService.this, "ON correction: aborted before final write - conditions no longer call for bypass ON");
                    return;
                }
                Pc.WriteResult r1 = Pc.write(PassService.this, 1);
                Pc.log(PassService.this, "ON correction: pass_through=1 readback=" + r1.readback
                        + (r1.error != null ? " err=" + r1.error : ""));
                try { Thread.sleep(15000L); } catch (InterruptedException ignored) {}
                int ca = currentAvgUa();
                int cn = currentNowUa();
                long cc = chargeCounterUah();
                boolean backInRange = (cn != Integer.MIN_VALUE && cn <= ON_DROP_UA)
                        || (cn == Integer.MIN_VALUE && ca != Integer.MIN_VALUE && ca <= ON_DROP_UA);
                Pc.log(PassService.this, "ON correction: after toggle curAvg=" + ca + "uA curNow=" + cn
                        + "uA cc=" + cc + "uAh - " + (backInRange ? "current back to bypass range" : "STILL CHARGING"));
                if (cc >= 0) settledCc = cc;
                logTelemetry("on-fix-" + attempt);
            } finally {
                onFixRunning = false;
                releaseSeqWake(wl);
                final long finalCc = settledCc;
                if (!destroyed) {
                    handler.post(() -> {
                        if (destroyed) return;
                        if (onBaselineLevel >= 0) {
                            if (finalCc >= 0) onChargeBaselineUah = finalCc;
                            onAssertedAt = System.currentTimeMillis() - 15_000L;
                            onSettled = false;
                            onPosCurrentSamples = 0;
                            onPosCurrentSince = 0L;
                        }
                        Intent st = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                        if (st != null) evaluate(st, "post-on-fix", false);
                    });
                }
            }
        }).start();
    }

    /** True if current rules (Hard Cap first, then Auto window + threshold)
     *  require bypass ON right now (plugged, any charger type). */
    private boolean wantsBypassOnNow() {
        Intent st = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (st == null) return false;
        int plugged = st.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (plugged == 0) return false;
        int lvl = st.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = st.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (lvl < 0 || scale <= 0) return false;
        int level = Math.round(lvl * 100f / scale);
        if (level < 25) return false;
        if (Pc.capWantsOn(this, level, true)) return true;
        if (!Pc.master(this)) return false;
        if (level < Pc.holdPct(this)) return false;
        Calendar cal = Calendar.getInstance();
        int nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        return Pc.inActiveWindow(this, nowMin);
    }

    /** True if a wired charger is still connected and current rules (Hard Cap
     *  or Auto window + threshold) still call for bypass ON. */
    private boolean stillWantsOn() {
        Intent st = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (st == null) return false;
        int plugged = st.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (plugged == 0 || isWirelessOnly(plugged)) return false;
        int lvl = st.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = st.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (lvl < 0 || scale <= 0) return false;
        int level = Math.round(lvl * 100f / scale);
        if (level < 25) return false;
        if (Pc.capWantsOn(this, level, true)) return true;
        if (!Pc.master(this)) return false;
        if (level < Pc.holdPct(this)) return false;
        Calendar cal = Calendar.getInstance();
        int nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        return Pc.inActiveWindow(this, nowMin);
    }

    private void doWrite(int v, int level, String why) {
        doWrite(v, level, why, false, false);
    }

    private void doWrite(int v, int level, String why, boolean fx, boolean isCap) {
        Pc.WriteResult r = Pc.write(this, v);
        if (r.verified(v)) {
            if (v == 1) {
                armRecheck();
                clearFxCheck();
                startOnEpisode(level);
            } else {
                cancelRecheck();
                resetOnTracking();
            }
            if (fx && v == 0) armFxCheck(level);
            clearWarning();
            Pc.log(this, "Set pass_through=" + v + " (" + why + ", batt " + level + "%) VERIFIED readback=" + r.readback);
            String label = v == 1
                    ? (isCap ? "Bypass ON · " + level + "% · cap " + Pc.capPct(this) + "%" : "Bypass ON · " + level + "%")
                    : "Bypass OFF · " + level + "%";
            updateNotif(label, v);
        } else {
            String msg = "WRITE FAILED pass_through->" + v + " (" + why + ") readback=" + r.readback
                    + (r.error != null ? " err=" + r.error : "");
            Pc.log(this, msg);
            postWarning(msg, "WRITE FAILED->" + v);
            updateNotif("Bypass write failed · " + level + "%", 2);
        }
    }
}
