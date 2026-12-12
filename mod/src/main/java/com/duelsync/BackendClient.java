package com.duelsync;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Session;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Connection to the DuelSync backend: one JSON object per line over TCP.
 * Runs on its own thread and reconnects automatically. Incoming messages are
 * handed to the DuelManager on the Minecraft main thread.
 */
public class BackendClient implements Runnable {
    private final String host;
    private final int port;
    private final DuelManager manager;
    private final JsonParser parser = new JsonParser();

    private volatile OutputStream out;
    private volatile boolean ready;

    public BackendClient(String host, int port, DuelManager manager) {
        this.host = host;
        this.port = port;
        this.manager = manager;
    }

    public boolean isReady() {
        return ready;
    }

    public void start() {
        Thread conn = new Thread(this, "DuelSync-Backend");
        conn.setDaemon(true);
        conn.start();

        Thread ping = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(20_000);
                } catch (InterruptedException e) {
                    return;
                }
                JsonObject o = new JsonObject();
                o.addProperty("t", "ping");
                send(o);
            }
        }, "DuelSync-Ping");
        ping.setDaemon(true);
        ping.start();
    }

    @Override
    public void run() {
        long backoff = 2_000;
        while (true) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 5_000);
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                out = socket.getOutputStream();
                backoff = 2_000;
                DuelSync.LOG.info("Connected to backend {}:{}", host, port);

                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = in.readLine()) != null) {
                    handleLine(line);
                }
            } catch (IOException e) {
                DuelSync.LOG.warn("Backend connection problem: {}", e.toString());
            } finally {
                boolean wasReady = ready;
                out = null;
                ready = false;
                if (wasReady) {
                    Minecraft.getMinecraft().addScheduledTask((Runnable) manager::onDisconnected);
                }
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(backoff * 2, 30_000);
        }
    }

    private void handleLine(String line) {
        final JsonObject msg;
        try {
            JsonElement el = parser.parse(line);
            if (!el.isJsonObject()) return;
            msg = el.getAsJsonObject();
        } catch (Exception e) {
            DuelSync.LOG.warn("Bad message from backend: {}", line);
            return;
        }
        String type = msg.has("t") ? msg.get("t").getAsString() : "";

        if ("auth".equals(type)) {
            authenticate(msg.get("serverId").getAsString());
            return;
        }
        if ("welcome".equals(type)) {
            ready = true;
        }
        Minecraft.getMinecraft().addScheduledTask((Runnable) () -> manager.handle(msg));
    }

    /**
     * Proves to the backend that we own this Minecraft account, the same way joining
     * an online-mode server does: we tell Mojang we're joining "serverId", and the
     * backend asks Mojang to confirm it. Our access token never leaves this PC.
     */
    private void authenticate(String serverId) {
        Minecraft mc = Minecraft.getMinecraft();
        Session session = mc.getSession();
        try {
            mc.getSessionService().joinServer(session.getProfile(), session.getToken(), serverId);
        } catch (Exception e) {
            DuelSync.LOG.warn("Mojang session join failed (fine only if the backend allows offline accounts): {}", e.toString());
        }
        JsonObject hello = new JsonObject();
        hello.addProperty("t", "hello");
        hello.addProperty("name", session.getUsername());
        hello.addProperty("uuid", session.getPlayerID());
        hello.addProperty("version", DuelSync.VERSION);
        send(hello);
    }

    public synchronized boolean send(JsonObject obj) {
        OutputStream o = out;
        if (o == null) return false;
        try {
            o.write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            o.flush();
            return true;
        } catch (IOException e) {
            DuelSync.LOG.warn("Failed to send to backend: {}", e.toString());
            return false;
        }
    }
}
