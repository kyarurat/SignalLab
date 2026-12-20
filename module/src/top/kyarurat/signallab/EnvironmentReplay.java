package top.kyarurat.signallab;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.net.wifi.WifiSsid;
import android.os.Build;
import android.os.SystemClock;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Owned by a single scoped Hooks.Frame. No scans, IPC, logging or persistent state. */
@SuppressWarnings("deprecation")
final class EnvironmentReplay {
    private static final int LIMIT = 64;
    private static final Pattern MAC = Pattern.compile("(?i)[0-9a-f]{2}(?::[0-9a-f]{2}){5}");
    private final List<android.net.wifi.ScanResult> wifi = new ArrayList<>();
    private final List<Beacon> ble = new ArrayList<>();
    private final String summary;

    EnvironmentReplay(JSONObject env) {
        JSONArray aps = env == null ? null : env.optJSONArray("wifi");
        for (int i = 0; aps != null && i < Math.min(LIMIT, aps.length()); i++) {
            JSONObject row = aps.optJSONObject(i);
            if (row == null) continue;
            String bssid = text(row, "bssid", 17);
            if (!MAC.matcher(bssid).matches()) continue;
            android.net.wifi.ScanResult ap = new android.net.wifi.ScanResult();
            ap.SSID = text(row, "ssid", 32);
            ap.BSSID = bssid;
            ap.level = row.optInt("rssi", -127);
            ap.frequency = row.optInt("frequency", 0);
            ap.capabilities = "";
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    // The SDK exposes getWifiSsid(), but no public setter.
                    XposedHelpers.setObjectField(ap, "wifiSsid",
                            WifiSsid.fromBytes(ap.SSID.getBytes(StandardCharsets.UTF_8)));
                } catch (RuntimeException | LinkageError ignored) {
                    // The legacy SSID field remains available on other framework versions.
                }
            }
            wifi.add(ap);
        }
        if (wifi.isEmpty()) summary = null;
        else {
            android.net.wifi.ScanResult first = wifi.get(0);
            summary = wifi.size() + " 个 · " + (first.SSID.isEmpty() ? "隐藏网络" : first.SSID)
                    + " · " + first.BSSID + " · " + first.level + " dBm";
        }

        JSONArray radios = env == null ? null : env.optJSONArray("ble");
        for (int i = 0; radios != null && i < Math.min(LIMIT, radios.length()); i++) {
            JSONObject row = radios.optJSONObject(i);
            if (row == null) continue;
            String address = text(row, "address", 17);
            if (MAC.matcher(address).matches()) {
                ble.add(new Beacon(text(row, "name", 248), address.toUpperCase(Locale.ROOT),
                        row.optInt("rssi", -127)));
            }
        }
    }

    private static String text(JSONObject row, String key, int limit) {
        Object value = row.opt(key);
        return value instanceof String && ((String) value).length() <= limit ? (String) value : "";
    }

    String wifiSummary() { return summary; }

    List<android.net.wifi.ScanResult> wifiScans() {
        // ScanResult is mutable. Keep the frame's templates private even across repeated reads.
        List<android.net.wifi.ScanResult> results = new ArrayList<>(wifi.size());
        long nowUs = SystemClock.elapsedRealtimeNanos() / 1000L;
        for (android.net.wifi.ScanResult ap : wifi) {
            android.net.wifi.ScanResult copy = new android.net.wifi.ScanResult(ap);
            copy.timestamp = nowUs;
            results.add(copy);
        }
        return results;
    }

    private static final class Beacon {
        final String name, address;
        final int rssi;
        Beacon(String name, String address, int rssi) {
            // Preserve the snapshot's empty name without exposing the original advertiser.
            this.name = name;
            this.address = address;
            this.rssi = rssi;
        }
    }

    // Identity, not BluetoothDevice.equals(): a paired device with the same address must
    // remain untouched unless that particular instance came from a scan.
    private static final class Binding {
        final WeakReference<ScanResult> scan;
        final WeakReference<BluetoothDevice> device;
        final WeakReference<ScanRecord> record;
        final Beacon beacon;
        Binding(ScanResult scan, BluetoothDevice device, ScanRecord record, Beacon beacon) {
            this.scan = new WeakReference<>(scan);
            this.device = new WeakReference<>(device);
            this.record = new WeakReference<>(record);
            this.beacon = beacon;
        }
    }

    private final Binding[] recent = new Binding[128];
    private int cursor;
    private final HashMap<String, Beacon> assignments = new HashMap<>();
    private synchronized Beacon lookup(Object obj) {
        for (int i = 1; i <= recent.length; i++) {
            Binding b = recent[(cursor + recent.length - i) % recent.length];
            if (b == null) break;
            if (b.scan.get() == obj || b.device.get() == obj || b.record.get() == obj) return b.beacon;
        }
        return null;
    }

    private synchronized void bind(ScanResult scan, BluetoothDevice device, ScanRecord record,
            String address) {
        Beacon beacon = assignments.get(address);
        if (beacon == null) {
            // Spread distinct advertisers across the saved entries. Never evict and
            // reassign an existing address during a frame, even amid rotating BLE IDs.
            if (assignments.size() < 256) {
                beacon = ble.get(assignments.size() % ble.size());
                assignments.put(address, beacon);
            } else {
                beacon = ble.get(Math.floorMod(address.hashCode(), ble.size()));
            }
        }
        recent[cursor] = new Binding(scan, device, record, beacon);
        cursor = (cursor + 1) % recent.length;
    }

    private static final Object[] NO_ARGS = new Object[0];
    private static final Method DEVICE = method(ScanResult.class, "getDevice");
    private static final Method RECORD = method(ScanResult.class, "getScanRecord");
    private static final Method ADDRESS = method(BluetoothDevice.class, "getAddress");

    private static Method method(Class<?> type, String name) {
        try { return type.getMethod(name); }
        catch (ReflectiveOperationException | SecurityException ignored) { return null; }
    }

    // Read the public getters without re-entering our hooks or recording internal reads.
    private static Object original(Method getter, Object receiver) {
        if (getter == null) return null;
        try { return XposedBridge.invokeOriginalMethod(getter, receiver, NO_ARGS); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return null; }
    }

    void remember(ScanResult scan, BluetoothDevice device) {
        if (scan == null || ble.isEmpty() || lookup(scan) != null) return;
        if (device == null) device = (BluetoothDevice) original(DEVICE, scan);
        if (device == null) return;
        String address = (String) original(ADDRESS, device);
        if (address == null || !MAC.matcher(address).matches()) return;
        ScanRecord record = (ScanRecord) original(RECORD, scan);
        bind(scan, device, record, address.toUpperCase(Locale.ROOT));
    }

    /** Bind a cached BluetoothDevice without requiring its ScanResult to still exist. */
    void rememberDevice(BluetoothDevice device) {
        if (device == null || ble.isEmpty() || lookup(device) != null) return;
        String address = (String) original(ADDRESS, device);
        if (address != null && MAC.matcher(address).matches())
            bind(null, device, null, address.toUpperCase(Locale.ROOT));
    }

    Object bleValue(int field, Object obj, Object original) {
        if (obj == null || ble.isEmpty()) return original;
        if (field == 10 && obj instanceof ScanResult) remember((ScanResult) obj, null);
        Beacon b = lookup(obj);
        if (b == null) return original;
        if (field == 8 && (obj instanceof BluetoothDevice || obj instanceof ScanRecord)) return b.name;
        if (field == 9 && obj instanceof BluetoothDevice) return b.address;
        if (field == 10 && obj instanceof ScanResult) return b.rssi;
        return original;
    }
}
