package ru.miet.hardwareagent;

import com.sun.net.httpserver.HttpServer;
import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.GlobalMemory;
import oshi.hardware.HardwareAbstractionLayer;
import oshi.hardware.NetworkIF;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Hardware agent. Runs on a monitored server and answers GET /metrics with JSON:
 *
 * {"cpu":{"usagePercent":..,"cores":..,"loadAverage1m":..,"temperatureC":..},
 *  "memory":{"totalBytes":..,"usedBytes":..,"swapTotalBytes":..,"swapUsedBytes":..},
 *  "network":{"rxBytesPerSec":..,"txBytesPerSec":..,"rxBytesTotal":..,"txBytesTotal":..}}
 *
 * A background thread samples once per second, so CPU usage and network rates are
 * averages over the last interval and a request never blocks on measuring.
 * Values the machine cannot provide are -1.
 *
 * Usage: java Agent [port]   (default 8081, must match HardwareQuery.AGENT_PORT)
 */
public class Agent {

    private static final int DEFAULT_PORT = 8081;
    private static final long SAMPLE_INTERVAL_MS = 1000;

    private static final SystemInfo SYSTEM_INFO = new SystemInfo();
    private static final HardwareAbstractionLayer HAL = SYSTEM_INFO.getHardware();
    private static final CentralProcessor CPU = HAL.getProcessor();
    private static final GlobalMemory MEMORY = HAL.getMemory();
    private static final List<NetworkIF> NETWORK_IFS = HAL.getNetworkIFs();

    // State touched only by the sampler thread
    private static long[] prevTicks = CPU.getSystemCpuLoadTicks();
    private static long prevRx = -1;
    private static long prevTx = -1;
    private static long prevNanos = 0;

    /** Latest JSON; replaced atomically by the sampler, read by request threads. */
    private static volatile byte[] latestJson = "{}".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;

        // First sample immediately so the very first request already has data.
        // Rates are 0 until the second sample.
        sample();

        ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sampler");
            t.setDaemon(true);
            return t;
        });
        sampler.scheduleAtFixedRate(() -> {
            try {
                sample();
            } catch (Exception e) {
                System.err.println("Sampling failed: " + e.getMessage());
            }
        }, SAMPLE_INTERVAL_MS, SAMPLE_INTERVAL_MS, TimeUnit.MILLISECONDS);

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/metrics", exchange -> {
            try {
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                byte[] body = latestJson;
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        System.out.println("Agent listening on port " + port + ", GET /metrics");
    }

    private static void sample() {
        // CPU
        double cpuPercent = CPU.getSystemCpuLoadBetweenTicks(prevTicks) * 100.0;
        prevTicks = CPU.getSystemCpuLoadTicks();
        int cores = CPU.getLogicalProcessorCount();

        double load = -1;
        double[] avg = CPU.getSystemLoadAverage(1);
        if (avg.length > 0 && avg[0] >= 0) {
            load = avg[0]; // negative on Windows
        }

        double temp = -1;
        try {
            double t = HAL.getSensors().getCpuTemperature();
            if (t > 0) {
                temp = t; // OSHI returns 0 when unavailable
            }
        } catch (Exception ignored) {
        }

        // Memory
        long total = MEMORY.getTotal();
        long used = total - MEMORY.getAvailable();
        long swapTotal = MEMORY.getVirtualMemory().getSwapTotal();
        long swapUsed = MEMORY.getVirtualMemory().getSwapUsed();

        // Network: sum over all non-loopback interfaces
        long rx = 0;
        long tx = 0;
        for (NetworkIF ni : NETWORK_IFS) {
            if (isLoopback(ni)) {
                continue;
            }
            ni.updateAttributes();
            rx += ni.getBytesRecv();
            tx += ni.getBytesSent();
        }

        long now = System.nanoTime();
        double rxRate = 0;
        double txRate = 0;
        if (prevRx >= 0 && now > prevNanos) {
            double seconds = (now - prevNanos) / 1e9;
            // max(0, ..) guards against counter resets or an interface disappearing
            rxRate = Math.max(0, rx - prevRx) / seconds;
            txRate = Math.max(0, tx - prevTx) / seconds;
        }
        prevRx = rx;
        prevTx = tx;
        prevNanos = now;

        // Locale.ROOT so decimals always use '.', whatever the OS language is
        String json = String.format(Locale.ROOT,
                "{\"cpu\":{\"usagePercent\":%.2f,\"cores\":%d,\"loadAverage1m\":%.2f,\"temperatureC\":%.1f},"
                        + "\"memory\":{\"totalBytes\":%d,\"usedBytes\":%d,\"swapTotalBytes\":%d,\"swapUsedBytes\":%d},"
                        + "\"network\":{\"rxBytesPerSec\":%.1f,\"txBytesPerSec\":%.1f,\"rxBytesTotal\":%d,\"txBytesTotal\":%d}}",
                cpuPercent, cores, load, temp,
                total, used, swapTotal, swapUsed,
                rxRate, txRate, rx, tx);

        latestJson = json.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isLoopback(NetworkIF ni) {
        try {
            return ni.queryNetworkInterface().isLoopback();
        } catch (Exception e) {
            return ni.getName().equals("lo");
        }
    }
}