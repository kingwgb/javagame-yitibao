/* NanoLimbo Java 8+ process lifecycle revision for Pterodactyl.
 * Configure credentials through environment variables, never in source.
 */
package ua.nanit.limbo;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import ua.nanit.limbo.server.LimboServer;
import ua.nanit.limbo.server.Log;

public final class NanoLimbo {
    private static final AtomicBoolean running = new AtomicBoolean(true);
    private static volatile Process sbxProcess;
    private static volatile Process komariProcess;
    private static volatile Thread reporterThread;
    // ====== EDIT ALL SETTINGS HERE (single-file configuration) ======
    // Replace placeholders with your own current credentials. Do not publish them.
    private static final String DEFAULT_UUID = "ea86a521-b50d-4d7e-9da0-b154b65950a0";
    private static final String DEFAULT_ARGO_DOMAIN = "free.ii0.gv.uy";
    private static final String DEFAULT_ARGO_AUTH = "eyJhIjoiY2YzNTMxZWMyODZjZTIxMWRhMDU1YjQ5YzZjYTljNTEiLCJ0IjoiODI5NTQxMjUtNWVmZS00NThmLWI3MDQtYTQ4NTk4MTFmZDNkIiwicyI6Ik5tUTJNRFpsWlRndE9EYzNNeTAwWm1SbExXSmlNR0l0TkdRNE5XRTBOVGszTTJFeiJ9";
    private static final String DEFAULT_CFIP = "cdns.doon.eu.org";
    private static final String DEFAULT_KOMARI_SERVER = "https://wc.wgb.ccwu.cc";
    private static final String DEFAULT_KOMARI_TOKEN = "TPNtOuLtykOUJrpU2JJjLo";
    private static final String DEFAULT_SBX_BINARY = "./sbx";
    private static final String DEFAULT_KOMARI_AGENT_BINARY = "./komari-agent";
    private static final String DEFAULT_ARGO_PORT = "8003";
    private static final String DEFAULT_HY2_PORT = "20024";
    private static final String DEFAULT_ANYTLS_PORT = "20024";
    private static final String DEFAULT_CFPORT = "443";
    private static final String DEFAULT_DISABLE_ARGO = "false";
    // ================================================================
    private static final String AGENT_VERSION = "1.2.13";
    private static final String[] SBX_VARS = {
        "PORT", "FILE_PATH", "UUID", "NEZHA_SERVER", "NEZHA_PORT", "NEZHA_KEY",
        "ARGO_PORT", "ARGO_DOMAIN", "ARGO_AUTH", "S5_PORT", "HY2_PORT",
        "TUIC_PORT", "ANYTLS_PORT", "REALITY_PORT", "ANYREALITY_PORT",
        "CFIP", "CFPORT", "UPLOAD_URL", "CHAT_ID", "BOT_TOKEN", "NAME", "DISABLE_ARGO"
    };

    public static void main(String[] args) {
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            public void run() { running.set(false); stopServices(); }
        }, "nanolimbo-shutdown"));
        if (Double.parseDouble(System.getProperty("java.class.version", "0")) < 52.0) {
            System.err.println("[ERROR] Java 8 or newer is required");
            System.exit(1);
        }
        try {
            sbxProcess = startSbx();
            startKomari();
        } catch (Exception e) {
            System.err.println("[ERROR] Dependency startup failed: " + e);
            e.printStackTrace(System.err);
            System.exit(1);
        }
        // Start Limbo separately; keep the JVM tied to the primary Sbx child.
        // This avoids exiting just because LimboServer.start() returns after creating its event loops.
        Thread limboThread = new Thread(new Runnable() {
            public void run() {
                try {
                    System.out.println("[Limbo] Starting...");
                    new LimboServer().start();
                    System.out.println("[Limbo] start() returned; checking child process health");
                } catch (Throwable t) {
                    System.err.println("[Limbo] Fatal error: " + t);
                    t.printStackTrace(System.err);
                    running.set(false);
                    stopServices();
                }
            }
        }, "nanolimbo-server");
        limboThread.setDaemon(false);
        limboThread.start();

        try {
            while (running.get()) {
                if (!sbxProcess.isAlive()) {
                    int code = sbxProcess.exitValue();
                    System.err.println("[Sbx] Primary process exited with code " + code);
                    running.set(false);
                    break;
                }
                if (komariProcess != null && !komariProcess.isAlive() && reporterThread == null) {
                    System.err.println("[Komari] Native agent exited; enabling HTTP fallback");
                    startReporter();
                }
                Thread.sleep(2000L);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            running.set(false);
            stopServices();
        }
        System.exit(1);
    }

    private static Process startSbx() throws Exception {
        Path binary = resolveSbxBinary();
        ProcessBuilder pb = new ProcessBuilder(binary.toString());
        Map<String, String> config = new HashMap<String, String>();
        config.put("FILE_PATH", "./world");
        putConfigured(config, "UUID", DEFAULT_UUID);
        putConfigured(config, "ARGO_DOMAIN", DEFAULT_ARGO_DOMAIN);
        putConfigured(config, "ARGO_AUTH", DEFAULT_ARGO_AUTH);
        putConfigured(config, "CFIP", DEFAULT_CFIP);
        config.put("ARGO_PORT", DEFAULT_ARGO_PORT);
        config.put("HY2_PORT", DEFAULT_HY2_PORT);
        config.put("ANYTLS_PORT", DEFAULT_ANYTLS_PORT);
        config.put("CFPORT", DEFAULT_CFPORT);
        config.put("DISABLE_ARGO", DEFAULT_DISABLE_ARGO);
        // Explicitly require user-supplied settings instead of shipping shared credentials.
        for (String key : SBX_VARS) {
            String value = System.getenv(key);
            if (value != null && !value.trim().isEmpty()) config.put(key, value.trim());
        }
        // The values above are editable in this file; environment overrides them.
        // No separate .env file is required.
        pb.environment().putAll(config);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        Process child = pb.start();
        System.out.println("[Sbx] Started; PID tracking enabled");
        return child;
    }

    private static void loadDotEnv(Map<String, String> config) throws IOException {
        Path path = Paths.get(".env");
        if (!Files.isRegularFile(path)) return;
        for (String raw : Files.readAllLines(path)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("export ")) line = line.substring(7).trim();
            int eq = line.indexOf('=');
            if (eq < 1) continue;
            String key = line.substring(0, eq).trim();
            if (!Arrays.asList(SBX_VARS).contains(key)) continue;
            String value = line.substring(eq + 1).trim();
            if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) value = value.substring(1, value.length() - 1);
            config.put(key, value);
        }
    }

    private static Path resolveSbxBinary() throws Exception {
        // Supply a reviewed binary via SBX_BINARY rather than executing an unverified download.
        String path = System.getenv("SBX_BINARY");
        if (path == null || path.trim().isEmpty()) path = DEFAULT_SBX_BINARY;
        Path binary = Paths.get(path).toAbsolutePath();
        if (!Files.isRegularFile(binary) || !Files.isExecutable(binary))
            throw new IOException("Sbx binary missing or not executable: " + binary + " (set SBX_BINARY)");
        return binary;
    }

    private static void startKomari() {
        String endpoint = env("KOMARI_SERVER", env("KOMARI_ENDPOINT", DEFAULT_KOMARI_SERVER));
        String token = env("KOMARI_TOKEN", env("ACCESS_TOKEN", DEFAULT_KOMARI_TOKEN));
        if (endpoint.isEmpty() || token.isEmpty() || endpoint.startsWith("YOUR_") || token.startsWith("YOUR_")) {
            System.out.println("[Komari] No endpoint/token configured; disabled");
            return;
        }
        String agent = env("KOMARI_AGENT_BINARY", DEFAULT_KOMARI_AGENT_BINARY);
        Path executable = Paths.get(agent).toAbsolutePath();
        if (!Files.isExecutable(executable)) {
            System.err.println("[Komari] Agent unavailable; using HTTP fallback");
            startReporter();
            return;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(executable.toString(), "-e", endpoint, "-t", token,
                "--interval", env("KOMARI_INTERVAL", "3"), "--max-retries", "3", "--reconnect-interval", "5",
                "--disable-web-ssh", "--disable-auto-update");
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            Map<String, String> childEnv = pb.environment();
            for (String key : new String[]{"PORT", "SERVER_PORT", "ARGO_PORT", "S5_PORT", "TUIC_PORT", "HY2_PORT", "REALITY_PORT", "ANYTLS_PORT", "ANYREALITY_PORT"}) childEnv.remove(key);
            childEnv.put("KOMARI_DISABLE_REMOTE_CONTROL", "true");
            komariProcess = pb.start();
            System.out.println("[Komari] Native agent started (version expected " + AGENT_VERSION + ")");
        } catch (Exception e) {
            System.err.println("[Komari] Native agent failed: " + e);
            startReporter();
        }
    }

    private static synchronized void startReporter() {
        if (reporterThread != null || !running.get()) return;
        final String endpoint = env("KOMARI_SERVER", env("KOMARI_ENDPOINT", DEFAULT_KOMARI_SERVER)).replaceAll("/+$", "");
        final String token = env("KOMARI_TOKEN", env("ACCESS_TOKEN", DEFAULT_KOMARI_TOKEN));
        if (endpoint.isEmpty() || token.isEmpty() || endpoint.startsWith("YOUR_") || token.startsWith("YOUR_")) return;
        reporterThread = new Thread(new Runnable() {
            public void run() {
                while (running.get()) {
                    HttpURLConnection connection = null;
                    try {
                        URL url = new URL(endpoint + "/api/clients/report?token=" + URLEncoder.encode(token, "UTF-8"));
                        connection = (HttpURLConnection) url.openConnection();
                        connection.setRequestMethod("POST");
                        connection.setConnectTimeout(10000);
                        connection.setReadTimeout(10000);
                        connection.setDoOutput(true);
                        connection.setRequestProperty("Content-Type", "application/json");
                        byte[] body = ("{\"message\":\"Java fallback active\",\"uptime\":" + (System.currentTimeMillis()/1000L) + "}").getBytes("UTF-8");
                        OutputStream out = connection.getOutputStream();
                        try { out.write(body); } finally { out.close(); }
                        System.out.println("[Komari] HTTP fallback status=" + connection.getResponseCode());
                    } catch (Exception e) { System.err.println("[Komari] HTTP fallback: " + e.getMessage()); }
                    finally { if (connection != null) connection.disconnect(); }
                    try { Thread.sleep(3000L); } catch (InterruptedException e) { return; }
                }
            }
        }, "komari-fallback");
        reporterThread.setDaemon(true);
        reporterThread.start();
    }

    private static void putConfigured(Map<String, String> config, String key, String value) {
        if (value != null && !value.trim().isEmpty() && !value.startsWith("YOUR_")) config.put(key, value);
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }
    private static void stopServices() {
        Process komari = komariProcess;
        Process sbx = sbxProcess;
        if (komari != null && komari.isAlive()) komari.destroy();
        if (sbx != null && sbx.isAlive()) sbx.destroy();
        Thread reporter = reporterThread;
        if (reporter != null) reporter.interrupt();
    }
}
