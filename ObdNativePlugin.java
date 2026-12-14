package com.obdpersonal.utility;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Build;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(
    name = "ObdNative",
    permissions = {
        @Permission(
            alias = "bluetooth",
            strings = {
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            }
        ),
        @Permission(
            alias = "location",
            strings = {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
        )
    }
)
public class ObdNativePlugin extends Plugin {
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");

    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService writeExecutor = Executors.newSingleThreadExecutor();
    private Thread readerThread;

    private BluetoothSocket btSocket;
    private Socket wifiSocket;
    private InputStream activeIn;
    private OutputStream activeOut;
    private volatile boolean reading = false;

    private BluetoothAdapter getBluetoothAdapter() {
        BluetoothManager bm = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null && bm.getAdapter() != null) {
            return bm.getAdapter();
        }
        return BluetoothAdapter.getDefaultAdapter();
    }

    @PluginMethod
    public void requestBtPermissions(PluginCall call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissionForAlias("bluetooth", call, "btPermsCallback");
        } else {
            requestPermissionForAlias("location", call, "btPermsCallback");
        }
    }

    @PermissionCallback
    private void btPermsCallback(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("granted", true);
        call.resolve(ret);
    }

    @SuppressLint("MissingPermission")
    @PluginMethod
    public void listPairedDevices(PluginCall call) {
        try {
            BluetoothAdapter adapter = getBluetoothAdapter();
            if (adapter == null) {
                call.reject("Bluetooth não disponível neste dispositivo.");
                return;
            }
            if (!adapter.isEnabled()) {
                call.reject("Ative o Bluetooth do celular primeiro.");
                return;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            JSArray list = new JSArray();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    JSObject item = new JSObject();
                    item.put("name", d.getName() != null ? d.getName() : "Dispositivo Bluetooth");
                    item.put("address", d.getAddress());
                    list.put(item);
                }
            }
            JSObject ret = new JSObject();
            ret.put("devices", list);
            call.resolve(ret);
        } catch (SecurityException se) {
            call.reject("Permissão de Bluetooth negada. Autorize 'Dispositivos por perto' nas configurações do app.");
        } catch (Exception e) {
            call.reject("Erro ao listar pareados: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    @PluginMethod
    public void connectBluetooth(PluginCall call) {
        final String address = call.getString("address");
        if (address == null || address.trim().isEmpty()) {
            call.reject("Endereço MAC do dispositivo não informado.");
            return;
        }

        ioExecutor.execute(() -> {
            closeActiveConnection();
            try {
                BluetoothAdapter adapter = getBluetoothAdapter();
                if (adapter == null || !adapter.isEnabled()) {
                    call.reject("Bluetooth desligado ou indisponível.");
                    return;
                }
                try { adapter.cancelDiscovery(); } catch (Exception ignored) {}

                BluetoothDevice device = adapter.getRemoteDevice(address.trim());
                BluetoothSocket sock = null;
                Exception lastErr = null;

                // Tentativa 1: RFCOMM SPP padrão
                try {
                    sock = device.createRfcommSocketToServiceRecord(SPP_UUID);
                    sock.connect();
                } catch (Exception e1) {
                    lastErr = e1;
                    try { if (sock != null) sock.close(); } catch (Exception ignored) {}
                    sock = null;
                }

                // Tentativa 2: RFCOMM Insecure (muito compatível com Vgate iCar Pro BT 3.0)
                if (sock == null) {
                    try {
                        sock = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                        sock.connect();
                    } catch (Exception e2) {
                        lastErr = e2;
                        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
                        sock = null;
                    }
                }

                // Tentativa 3: Fallback canal RFCOMM 1
                if (sock == null) {
                    try {
                        Method m = device.getClass().getMethod("createRfcommSocket", int.class);
                        sock = (BluetoothSocket) m.invoke(device, 1);
                        if (sock != null) sock.connect();
                    } catch (Exception e3) {
                        lastErr = e3;
                        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
                        sock = null;
                    }
                }

                if (sock == null || !sock.isConnected()) {
                    call.reject("Falha ao conectar via Bluetooth Clássico: " + (lastErr != null ? lastErr.getMessage() : "sem resposta"));
                    return;
                }

                btSocket = sock;
                activeIn = sock.getInputStream();
                activeOut = sock.getOutputStream();
                startReaderLoop();

                JSObject ret = new JSObject();
                ret.put("connected", true);
                ret.put("name", device.getName() != null ? device.getName() : address);
                ret.put("address", address);
                call.resolve(ret);
            } catch (SecurityException se) {
                call.reject("Permissão de Bluetooth negada.");
            } catch (Exception e) {
                call.reject("Erro Bluetooth: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void connectWifi(PluginCall call) {
        final String host = call.getString("host", "192.168.0.10");
        final int port = call.getInt("port", 35000);

        ioExecutor.execute(() -> {
            closeActiveConnection();
            try {
                Socket sock = new Socket();
                sock.connect(new InetSocketAddress(host, port), 5000);
                sock.setTcpNoDelay(true);
                wifiSocket = sock;
                activeIn = sock.getInputStream();
                activeOut = sock.getOutputStream();
                startReaderLoop();

                JSObject ret = new JSObject();
                ret.put("connected", true);
                ret.put("host", host);
                ret.put("port", port);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("Falha Wi-Fi TCP (" + host + ":" + port + "): " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void sendCommand(PluginCall call) {
        final String command = call.getString("command");
        if (command == null || activeOut == null) {
            call.reject("Adaptador não conectado.");
            return;
        }
        writeExecutor.execute(() -> {
            try {
                byte[] payload = (command.trim() + "\r").getBytes(StandardCharsets.US_ASCII);
                activeOut.write(payload);
                activeOut.flush();
                call.resolve();
            } catch (Exception e) {
                call.reject("Erro ao enviar comando: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        ioExecutor.execute(() -> {
            closeActiveConnection();
            call.resolve();
        });
    }

    private void startReaderLoop() {
        reading = true;
        readerThread = new Thread(() -> {
            byte[] buf = new byte[1024];
            StringBuilder sb = new StringBuilder();
            try {
                while (reading && activeIn != null) {
                    int n = activeIn.read(buf);
                    if (n == -1) break;
                    if (n > 0) {
                        String chunk = new String(buf, 0, n, StandardCharsets.US_ASCII);
                        sb.append(chunk);
                        int promptIdx;
                        while ((promptIdx = sb.indexOf(">")) != -1) {
                            String msg = sb.substring(0, promptIdx).trim();
                            sb.delete(0, promptIdx + 1);
                            if (!msg.isEmpty()) {
                                JSObject evt = new JSObject();
                                evt.put("data", msg);
                                notifyListeners("obdData", evt);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (reading) {
                    reading = false;
                    JSObject evt = new JSObject();
                    evt.put("reason", "closed");
                    notifyListeners("obdDisconnected", evt);
                }
            }
        });
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void closeActiveConnection() {
        reading = false;
        try { if (activeIn != null) activeIn.close(); } catch (Exception ignored) {}
        try { if (activeOut != null) activeOut.close(); } catch (Exception ignored) {}
        try { if (btSocket != null) btSocket.close(); } catch (Exception ignored) {}
        try { if (wifiSocket != null) wifiSocket.close(); } catch (Exception ignored) {}
        activeIn = null;
        activeOut = null;
        btSocket = null;
        wifiSocket = null;
    }
}
