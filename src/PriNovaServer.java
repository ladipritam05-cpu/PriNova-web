import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * Built-in Java HTTP server for PriNova.
 *
 * Works both locally on your PC (with Ollama) and online on Render.com (with Google Gemini API).
 *
 * Environment variables (all optional for local use):
 *   PORT           -> Web port (default: 8080; Render sets this automatically)
 *   HOST           -> Bind address (default: 0.0.0.0)
 *   GEMINI_API_KEY -> If set, automatically switches to Google Gemini API
 *   GEMINI_MODEL   -> Default: gemini-3.5-flash-lite
 *   AI_PROVIDER    -> "gemini" or "ollama"
 *   OLLAMA_MODEL   -> Default: qwen2.5:1.5b
 */
public class PriNovaServer {

    private static final int PORT = parsePort(System.getenv("PORT"), 8080);
    private static final String HOST = envOrDefault("HOST", "0.0.0.0");
    private static final int MAX_REQUEST_BYTES = 128 * 1024; // 128 KB limit (includes chat history)
    private static final int RATE_LIMIT_PER_MINUTE = 20;    // Protects your free API quota
    private static final long RATE_WINDOW_MS = 60_000L;
    private static final Path PUBLIC_DIR = Path.of("public").toAbsolutePath().normalize();

    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry(".html", "text/html; charset=utf-8"),
            Map.entry(".css", "text/css; charset=utf-8"),
            Map.entry(".js", "application/javascript; charset=utf-8"),
            Map.entry(".json", "application/json; charset=utf-8"),
            Map.entry(".svg", "image/svg+xml"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".jpeg", "image/jpeg"),
            Map.entry(".webp", "image/webp"),
            Map.entry(".ico", "image/x-icon")
    );

    private static final ConcurrentHashMap<String, RateBucket> rateBuckets = new ConcurrentHashMap<>();
    private static final OllamaService aiService = new OllamaService();

    public static void main(String[] args) throws IOException {
        if (!Files.isDirectory(PUBLIC_DIR)) {
            System.err.println("ERROR: Could not find 'public' folder at: " + PUBLIC_DIR);
            System.err.println("Please run PriNovaServer from inside the prinova-web folder.");
            System.exit(1);
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(HOST, PORT), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/api/health", PriNovaServer::handleHealth);
        server.createContext("/api/chat", PriNovaServer::handleChat);
        server.createContext("/", PriNovaServer::handleStaticFile);

        server.start();

        System.out.println("==========================================");
        System.out.println("  PriNova Web Server is running!");
        System.out.println("  Founded by: " + OllamaService.FOUNDER_NAME);
        System.out.println("  Address:    http://" + ("0.0.0.0".equals(HOST) ? "localhost" : HOST) + ":" + PORT);
        System.out.println("  Provider:   " + aiService.getProvider());
        System.out.println("  Model:      " + aiService.getModelName());
        System.out.println("  Press Ctrl+C to stop.");
        System.out.println("==========================================");
    }

    private static void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJsonError(exchange, 405, "Method not allowed");
            return;
        }

        boolean online = aiService.isOnline();
        String json = "{\"status\":\"ok\","
                + "\"online\":" + online + ","
                + "\"ollamaOnline\":" + online + ","
                + "\"provider\":\"" + OllamaService.escapeJson(aiService.getProvider()) + "\","
                + "\"model\":\"" + OllamaService.escapeJson(aiService.getModelName()) + "\","
                + "\"founder\":\"" + OllamaService.escapeJson(OllamaService.FOUNDER_NAME) + "\"}";

        sendJson(exchange, 200, json);
    }

    private static void handleChat(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJsonError(exchange, 405, "Method not allowed. Use POST.");
            return;
        }

        String clientIp = getClientIp(exchange);
        if (!allowRequest(clientIp)) {
            sendJsonError(exchange, 429, "Too many messages right now. Please wait a minute and try again.");
            return;
        }

        String requestBody;
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_REQUEST_BYTES + 1);
            if (bytes.length > MAX_REQUEST_BYTES) {
                sendJsonError(exchange, 413, "Message is too long (max 128 KB).");
                return;
            }
            requestBody = new String(bytes, StandardCharsets.UTF_8);
        }

        String message = OllamaService.extractTopLevelString(requestBody, "message");
        if (message == null || message.trim().isEmpty()) {
            sendJsonError(exchange, 400, "Please enter a message before sending.");
            return;
        }

        List<OllamaService.ChatMessage> history = OllamaService.extractHistory(requestBody);

        // Open AI stream first so connection errors return a clean HTTP 502 JSON error
        HttpResponse<InputStream> aiResponse;
        try {
            aiResponse = aiService.openChatStream(message.trim(), history);
        } catch (IOException e) {
            String detail = e.getMessage() == null || e.getMessage().isBlank()
                    ? "Could not reach the AI service right now. Please try again."
                    : e.getMessage();
            sendJsonError(exchange, 502, detail);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJsonError(exchange, 500, "Request was interrupted.");
            return;
        }

        // Stream chunks back as newline-delimited JSON (NDJSON)
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/x-ndjson; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        addSecurityHeaders(headers);
        exchange.sendResponseHeaders(200, 0);

        try (OutputStream out = exchange.getResponseBody();
             InputStream aiStream = aiResponse.body()) {

            aiService.readStream(aiStream, token -> {
                String line = "{\"token\":\"" + OllamaService.escapeJson(token) + "\"}\n";
                try {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException writeErr) {
                    throw new ClientDisconnectedException(writeErr);
                }
            });

            out.write("{\"done\":true}\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (ClientDisconnectedException ignored) {
            // Normal when the user clicks Stop or closes the tab
        } catch (IOException e) {
            System.err.println("Stream error: " + e.getMessage());
        }
    }

    private static void handleStaticFile(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            sendText(exchange, 405, "Method Not Allowed");
            return;
        }

        String rawPath = exchange.getRequestURI().getPath();
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            rawPath = "/index.html";
        }

        // Prevent path traversal (e.g. /../../secret)
        String relativePath = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        Path target = PUBLIC_DIR.resolve(relativePath).normalize();

        if (!target.startsWith(PUBLIC_DIR) || !Files.isRegularFile(target)) {
            sendText(exchange, 404, "404 - File Not Found");
            return;
        }

        String fileName = target.getFileName().toString().toLowerCase();
        String contentType = "application/octet-stream";
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex != -1) {
            contentType = MIME_TYPES.getOrDefault(
                    fileName.substring(dotIndex), "application/octet-stream");
        }

        byte[] content = Files.readAllBytes(target);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        addSecurityHeaders(headers);

        if ("HEAD".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }

        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(content);
        }
    }

    private static String getClientIp(HttpExchange exchange) {
        String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma == -1 ? forwarded : forwarded.substring(0, comma)).trim();
        }
        return exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    private static boolean allowRequest(String ip) {
        long now = System.currentTimeMillis();

        // Keep memory bounded if many unique visitors connect
        if (rateBuckets.size() > 5_000) {
            rateBuckets.entrySet().removeIf(entry -> now - entry.getValue().windowStart > RATE_WINDOW_MS);
        }

        RateBucket bucket = rateBuckets.compute(ip, (k, existing) -> {
            if (existing == null || now - existing.windowStart > RATE_WINDOW_MS) {
                return new RateBucket(now, 1);
            }
            existing.count++;
            return existing;
        });

        return bucket.count <= RATE_LIMIT_PER_MINUTE;
    }

    private static void addSecurityHeaders(Headers headers) {
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        addSecurityHeaders(headers);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendJsonError(HttpExchange exchange, int statusCode, String message) throws IOException {
        sendJson(exchange, statusCode, "{\"error\":\"" + OllamaService.escapeJson(message) + "\"}");
    }

    private static void sendText(HttpExchange exchange, int statusCode, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/plain; charset=utf-8");
        addSecurityHeaders(headers);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String envOrDefault(String name, String fallback) {
        String val = System.getenv(name);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }

    private static int parsePort(String val, int fallback) {
        if (val == null || val.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return (parsed > 0 && parsed <= 65535) ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static final class RateBucket {
        final long windowStart;
        int count;

        RateBucket(long windowStart, int count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }

    private static class ClientDisconnectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ClientDisconnectedException(Throwable cause) {
            super(cause);
        }
    }
}
