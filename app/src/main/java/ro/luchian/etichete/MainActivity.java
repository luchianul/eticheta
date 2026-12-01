package ro.luchian.etichete;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.*;
import android.util.Base64;
import android.webkit.*;
import java.util.*;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.provider.MediaStore;
import android.widget.Toast;
import java.io.*;

/* WebView cu aplicația + punte Bluetooth LE către imprimanta Fichero D11s.
   Pagina vede un navigator.bluetooth simplificat (vezi polyfill-ul din index.html). */
@SuppressLint("MissingPermission")
public class MainActivity extends Activity {
    UUID svcUuid = UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb");
    String[] prefixes = {"FICHERO", "D11S"};
    int writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    static final UUID WR = UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb");
    static final UUID NT = UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    WebView web;
    final Handler h = new Handler(Looper.getMainLooper());
    BluetoothGatt gatt;
    BluetoothGattCharacteristic wch;
    BluetoothLeScanner scanner;
    ScanCallback scanCb;
    final ArrayDeque<Object[]> q = new ArrayDeque<>();
    boolean writing = false, connecting = false;
    String devName = "FICHERO";

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#FFD84D"));
        if (Build.VERSION.SDK_INT >= 23) getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);
        web.setBackgroundColor(Color.parseColor("#FFD84D"));
        web.addJavascriptInterface(new Bridge(), "NativeBle");
        web.addJavascriptInterface(new FileBridge(), "NativeFile");
        web.setWebChromeClient(new WebChromeClient());
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    void js(String code) { h.post(() -> web.evaluateJavascript(code, null)); }
    void emit(String type, String a) { js("window.__ble&&window.__ble('" + type + "'," + (a == null ? "null" : "'" + a.replace("'", "") + "'") + ")"); }

    class Bridge {
        @JavascriptInterface public void connect() { h.post(MainActivity.this::startConnect); }
        @JavascriptInterface public void connectWith(String cfg) {
            try {
                org.json.JSONObject o = new org.json.JSONObject(cfg);
                org.json.JSONArray p = o.getJSONArray("prefixes");
                String[] pr = new String[p.length()];
                for (int i = 0; i < pr.length; i++) pr[i] = p.getString(i).toUpperCase(Locale.ROOT);
                UUID u = UUID.fromString(o.getString("svc"));
                h.post(() -> { prefixes = pr; svcUuid = u; startConnect(); });
            } catch (Exception e) { emit("err", "cfg"); }
        }
        @JavascriptInterface public void disconnect() { h.post(() -> { if (gatt != null) { gatt.disconnect(); } }); }
        @JavascriptInterface public void write(String b64, int id) {
            byte[] d = Base64.decode(b64, Base64.DEFAULT);
            h.post(() -> { q.add(new Object[]{d, id}); pump(); });
        }
    }

    class FileBridge {
        @JavascriptInterface public void save(String name, String b64, String mime) {
            byte[] d = Base64.decode(b64, Base64.DEFAULT);
            h.post(() -> saveFile(name, d, mime == null || mime.isEmpty() ? "application/octet-stream" : mime));
        }
    }

    void saveFile(String name, byte[] d, String mime) {
        try {
            Uri uri;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                try (OutputStream o = getContentResolver().openOutputStream(uri)) { o.write(d); }
                Intent v = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Toast.makeText(this, "Salvat în Descărcări: " + name, Toast.LENGTH_LONG).show();
                try { startActivity(Intent.createChooser(v, name)); } catch (Exception ignored) {}
            } else {
                File f = new File(getExternalFilesDir(null), name);
                try (OutputStream o = new FileOutputStream(f)) { o.write(d); }
                Toast.makeText(this, "Salvat: " + f.getAbsolutePath(), Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "Nu s-a putut salva: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    String[] perms() {
        if (Build.VERSION.SDK_INT >= 31) return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    boolean hasPerms() {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String p : perms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    void startConnect() {
        if (!hasPerms()) { requestPermissions(perms(), 7); return; }
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null || !ad.isEnabled()) {
            emit("err", "bt_off");
            try { startActivity(new android.content.Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception ignored) {}
            return;
        }
        if (connecting) return;
        closeGatt();
        scanner = ad.getBluetoothLeScanner();
        if (scanner == null) { emit("err", "bt_off"); return; }
        connecting = true;
        scanCb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                String n = r.getDevice().getName();
                if (n == null && r.getScanRecord() != null) n = r.getScanRecord().getDeviceName();
                if (n == null) return;
                String u = n.toUpperCase(Locale.ROOT);
                boolean ok = false;
                for (String p : prefixes) if (u.startsWith(p)) { ok = true; break; }
                if (!ok) return;
                stopScan();
                devName = n;
                BluetoothDevice dev = r.getDevice();
                h.post(() -> gatt = Build.VERSION.SDK_INT >= 23
                        ? dev.connectGatt(MainActivity.this, false, gcb, BluetoothDevice.TRANSPORT_LE)
                        : dev.connectGatt(MainActivity.this, false, gcb));
            }
            @Override public void onScanFailed(int code) { connecting = false; emit("err", "scan"); }
        };
        ScanSettings ss = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanner.startScan(null, ss, scanCb);
        h.postDelayed(() -> { if (scanCb != null) { stopScan(); connecting = false; emit("err", "notfound"); } }, 12000);
    }

    void stopScan() { try { if (scanner != null && scanCb != null) scanner.stopScan(scanCb); } catch (Exception ignored) {} scanCb = null; }

    void closeGatt() {
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) {} }
        gatt = null; wch = null; q.clear(); writing = false;
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] res) {
        if (hasPerms()) startConnect(); else emit("err", "perm");
    }

    final BluetoothGattCallback gcb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            h.post(() -> {
                if (state == BluetoothProfile.STATE_CONNECTED) { g.requestMtu(247); }
                else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    boolean wasConnecting = connecting; connecting = false;
                    List<Object[]> pend = new ArrayList<>(q);
                    try { g.close(); } catch (Exception ignored) {}
                    if (g == gatt) { gatt = null; wch = null; q.clear(); writing = false; }
                    if (wasConnecting) emit("err", "connect"); else emit("disc", null);
                }
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { h.post(g::discoverServices); }
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            h.post(() -> {
                BluetoothGattService s = g.getService(svcUuid);
                if (s == null) { connecting = false; emit("err", "service"); g.disconnect(); return; }
                wch = s.getCharacteristic(WR);
                if (wch == null) wch = s.getCharacteristic(UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb"));
                BluetoothGattCharacteristic n = s.getCharacteristic(NT);
                if (n == null) n = s.getCharacteristic(UUID.fromString("0000ff03-0000-1000-8000-00805f9b34fb"));
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int pp = c.getProperties();
                    if (wch == null && (pp & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) wch = c;
                    if (n == null && (pp & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) n = c;
                }
                if (wch == null) { connecting = false; emit("err", "service"); g.disconnect(); return; }
                writeType = (wch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
                if (n == null) { connecting = false; emit("ok", devName); return; }
                g.setCharacteristicNotification(n, true);
                BluetoothGattDescriptor d = n.getDescriptor(CCCD);
                if (d != null) {
                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(d);
                } else { connecting = false; emit("ok", devName); }
            });
        }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            h.post(() -> { connecting = false; emit("ok", devName); });
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v != null) emit("n", Base64.encodeToString(v, Base64.NO_WRAP));
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            h.post(() -> { writing = false; Object[] it = q.poll(); if (it != null) emit("w", String.valueOf(it[1])); pump(); });
        }
    };

    void pump() {
        if (writing || q.isEmpty() || gatt == null || wch == null) return;
        byte[] d = (byte[]) q.peek()[0];
        wch.setWriteType(writeType);
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) ok = gatt.writeCharacteristic(wch, d, writeType) == BluetoothStatusCodes.SUCCESS;
        else { wch.setValue(d); ok = gatt.writeCharacteristic(wch); }
        if (ok) writing = true; else h.postDelayed(this::pump, 15);
    }

    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }
    @Override protected void onDestroy() { stopScan(); closeGatt(); super.onDestroy(); }
}
