package com.duelsync.core;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tiny MQTT 3.1.1 client (QoS 0 only) so the mod needs no extra libraries.
 * Connects to a broker over plain TCP, reconnects on its own, and re-subscribes after reconnecting.
 */
public final class MqttClient {
    public interface Listener {
        void onMessage(String topic, String payload);
        void onConnectionChanged(boolean connected);
        void onLog(String message);
    }

    private final String host;
    private final int port;
    private final Listener listener;
    private final String clientId;
    private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();

    private volatile OutputStream out;
    private volatile boolean connected;
    private volatile boolean running = true;
    private volatile Socket socket;
    private int packetId = 1;
    /** Sends happen here, so a slow relay never holds up the game or the other relay. */
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DuelSync-MQTT-Send");
        t.setDaemon(true);
        return t;
    });

    public MqttClient(String host, int port, Listener listener) {
        this.host = host;
        this.port = port;
        this.listener = listener;
        byte[] r = new byte[8];
        new SecureRandom().nextBytes(r);
        StringBuilder sb = new StringBuilder("ds-");
        for (byte b : r) sb.append(String.format("%02x", b));
        this.clientId = sb.toString();
    }

    public boolean isConnected() {
        return connected;
    }

    public void start() {
        Thread conn = new Thread(this::runLoop, "DuelSync-MQTT");
        conn.setDaemon(true);
        conn.start();

        Thread ping = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(20_000);
                } catch (InterruptedException e) {
                    return;
                }
                if (connected) write(new byte[]{(byte) 0xC0, 0x00}); // PINGREQ
            }
        }, "DuelSync-MQTT-Ping");
        ping.setDaemon(true);
        ping.start();
    }

    public void stop() {
        running = false;
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    public void subscribe(String topic) {
        subscriptions.add(topic);
        if (connected) sendSubscribe(topic);
    }

    public void unsubscribe(String topic) {
        subscriptions.remove(topic);
        if (!connected) return;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int id;
        synchronized (this) {
            id = packetId++;
            if (packetId > 0xFFFF) packetId = 1;
        }
        body.write(id >> 8);
        body.write(id);
        writeString(body, topic);
        write(packet(0xA2, body.toByteArray()));
    }

    public boolean publish(String topic, String payload) {
        if (!connected) return false;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, topic);
        byte[] p = payload.getBytes(StandardCharsets.UTF_8);
        body.write(p, 0, p.length);
        final byte[] packet = packet(0x30, body.toByteArray());
        sender.execute(() -> write(packet));
        return true;
    }

    // ------------------------------------------------------------------ internals

    private void runLoop() {
        long backoff = 2_000;
        while (running) {
            try (Socket s = new Socket()) {
                socket = s;
                s.connect(new InetSocketAddress(host, port), 8_000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(90_000);
                out = s.getOutputStream();
                DataInputStream in = new DataInputStream(s.getInputStream());

                // CONNECT
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                writeString(body, "MQTT");
                body.write(4);    // protocol level 3.1.1
                body.write(0x02); // clean session
                body.write(0);
                body.write(60);   // keep alive seconds
                writeString(body, clientId);
                if (!write(packet(0x10, body.toByteArray()))) throw new IOException("write failed");

                int header = in.readUnsignedByte();
                byte[] ack = readBody(in);
                if ((header >> 4) != 2 || ack.length < 2 || ack[1] != 0) {
                    throw new IOException("broker refused connection (code " + (ack.length > 1 ? ack[1] : -1) + ")");
                }

                connected = true;
                backoff = 2_000;
                listener.onLog("Connected to " + host + ":" + port);
                for (String t : subscriptions) sendSubscribe(t);
                listener.onConnectionChanged(true);

                while (running) {
                    int h = in.readUnsignedByte();
                    byte[] b = readBody(in);
                    if ((h >> 4) == 3) handlePublish(h, b);
                    // CONNACK / SUBACK / PINGRESP need no handling.
                }
            } catch (IOException e) {
                if (running) listener.onLog("Connection problem: " + e);
            } finally {
                boolean was = connected;
                connected = false;
                out = null;
                socket = null;
                if (was) listener.onConnectionChanged(false);
            }
            if (!running) return;
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(backoff * 2, 30_000);
        }
    }

    private void handlePublish(int header, byte[] b) {
        int qos = (header >> 1) & 3;
        if (b.length < 2) return;
        int tlen = ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
        int pos = 2 + tlen;
        if (pos > b.length) return;
        String topic = new String(b, 2, tlen, StandardCharsets.UTF_8);
        if (qos > 0) {
            if (pos + 2 > b.length) return;
            int id = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
            pos += 2;
            if (qos == 1) write(new byte[]{0x40, 0x02, (byte) (id >> 8), (byte) id}); // PUBACK
        }
        String payload = new String(b, pos, b.length - pos, StandardCharsets.UTF_8);
        try {
            listener.onMessage(topic, payload);
        } catch (Throwable t) {
            listener.onLog("Message handler error: " + t);
        }
    }

    private void sendSubscribe(String topic) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int id;
        synchronized (this) {
            id = packetId++;
            if (packetId > 0xFFFF) packetId = 1;
        }
        body.write(id >> 8);
        body.write(id);
        writeString(body, topic);
        body.write(0); // QoS 0
        write(packet(0x82, body.toByteArray()));
    }

    private synchronized boolean write(byte[] data) {
        OutputStream o = out;
        if (o == null) return false;
        try {
            o.write(data);
            o.flush();
            return true;
        } catch (IOException e) {
            listener.onLog("Write failed: " + e);
            return false;
        }
    }

    private static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.write(type);
        int len = body.length;
        do {
            int digit = len % 128;
            len /= 128;
            if (len > 0) digit |= 0x80;
            p.write(digit);
        } while (len > 0);
        p.write(body, 0, body.length);
        return p.toByteArray();
    }

    private static byte[] readBody(DataInputStream in) throws IOException {
        int len = 0, mult = 1, digit;
        int count = 0;
        do {
            digit = in.readUnsignedByte();
            len += (digit & 0x7F) * mult;
            mult *= 128;
            if (++count > 4) throw new IOException("bad packet length");
        } while ((digit & 0x80) != 0);
        if (len > 256 * 1024) throw new IOException("packet too large");
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    private static void writeString(ByteArrayOutputStream o, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.write(b.length >> 8);
        o.write(b.length);
        o.write(b, 0, b.length);
    }
}
