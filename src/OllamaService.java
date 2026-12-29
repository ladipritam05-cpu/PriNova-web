import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * Handles communication between PriNova and the AI engine.
 *
 * Supports two modes automatically using environment variables:
 *   1. Cloud mode (Render.com): Set GEMINI_API_KEY -> uses Google Gemini API
 *   2. Local mode (your PC):    Leave GEMINI_API_KEY empty -> uses local Ollama
 *
 * You can override the provider anytime with AI_PROVIDER=ollama or AI_PROVIDER=gemini.
 */
public class OllamaService {

    // --- Easy founder / identity settings ---
    public static final String FOUNDER_NAME = "LADI PRITAM KUMAR";
    public static final String SYSTEM_PROMPT =
            "You are PriNova, a helpful AI assistant founded by " + FOUNDER_NAME + ". "
            + "Whenever someone asks who founded, created, built, or owns PriNova (or you), "
            + "clearly state that " + FOUNDER_NAME + " is the founder of PriNova.";

    // --- Local Ollama settings ---
    public static final String OLLAMA_BASE_URL = envOrDefault("OLLAMA_BASE_URL", "http://localhost:11434");
    public static final String OLLAMA_MODEL = envOrDefault("OLLAMA_MODEL", "qwen2.5:1.5b");
    public static final int OLLAMA_MAX_TOKENS = parsePositiveInt(System.getenv("OLLAMA_MAX_TOKENS"), 150);

    // --- Cloud Gemini API settings ---
    public static final String GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models/";
    public static final String GEMINI_MODEL = envOrDefault("GEMINI_MODEL", "gemini-3.5-flash-lite");
    public static final int GEMINI_MAX_TOKENS = parsePositiveInt(System.getenv("GEMINI_MAX_TOKENS"), 1024);

    private final HttpClient httpClient;
    private final String provider;
    private final String geminiApiKey;

    public OllamaService() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        String envKey = System.getenv("GEMINI_API_KEY");
        this.geminiApiKey = envKey == null ? "" : envKey.trim();

        String envProvider = System.getenv("AI_PROVIDER");
        if (envProvider != null && !envProvider.isBlank()) {
            this.provider = envProvider.trim().toLowerCase();
        } else {
            this.provider = this.geminiApiKey.isEmpty() ? "ollama" : "gemini";
        }
    }

    public String getProvider() {
        return provider;
    }

    public String getModelName() {
        return "gemini".equals(provider) ? GEMINI_MODEL : OLLAMA_MODEL;
    }

    /**
     * Quick status check for /api/health.
     */
    public boolean isOnline() {
        if ("gemini".equals(provider)) {
            return !geminiApiKey.isEmpty();
        }
        return isOllamaOnline();
    }

    public boolean isOllamaOnline() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(OLLAMA_BASE_URL + "/api/tags"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();

            HttpResponse<Void> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.discarding());

            return response.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Opens a streaming connection to whichever AI provider is active.
     * Validates HTTP 200 first so errors return a clean HTTP status before streaming starts.
     */
    public HttpResponse<InputStream> openChatStream(String message)
            throws IOException, InterruptedException {
        if ("gemini".equals(provider)) {
            return openGeminiStream(message);
        }
        return openOllamaStream(message);
    }

    /**
     * Reads streaming tokens from the active provider's response body.
     */
    public void readStream(InputStream responseBody, Consumer<String> onToken) throws IOException {
        if ("gemini".equals(provider)) {
            readGeminiStream(responseBody, onToken);
        } else {
            readOllamaStream(responseBody, onToken);
        }
    }

    // --- Ollama implementation ---
    private HttpResponse<InputStream> openOllamaStream(String message)
            throws IOException, InterruptedException {

        String json = "{\"model\":\"" + escapeJson(OLLAMA_MODEL) + "\","
                + "\"system\":\"" + escapeJson(SYSTEM_PROMPT) + "\","
                + "\"prompt\":\"" + escapeJson(message) + "\","
                + "\"stream\":true,"
                + "\"options\":{\"num_predict\":" + OLLAMA_MAX_TOKENS + "}}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(OLLAMA_BASE_URL + "/api/generate"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMinutes(5))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response = httpClient.send(
                request, HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            try (InputStream body = response.body()) {
                String errorText = new String(body.readAllBytes(), StandardCharsets.UTF_8);
                String parsedError = extractJsonString(errorText, "error");
                if (parsedError != null && !parsedError.isBlank()) {
                    throw new IOException("Ollama error (HTTP " + response.statusCode() + "): " + parsedError);
                }
            }
            throw new IOException("Ollama returned HTTP " + response.statusCode());
        }

        return response;
    }

    private void readOllamaStream(InputStream responseBody, Consumer<String> onToken) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(responseBody, StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }

                String error = extractJsonString(line, "error");
                if (error != null && !error.isEmpty()) {
                    throw new IOException("Ollama error: " + error);
                }

                String token = extractJsonString(line, "response");
                if (token != null && !token.isEmpty()) {
                    onToken.accept(token);
                }
            }
        }
    }

    // --- Google Gemini API implementation (streaming via Server-Sent Events) ---
    private HttpResponse<InputStream> openGeminiStream(String message)
            throws IOException, InterruptedException {

        if (geminiApiKey.isEmpty()) {
            throw new IOException("GEMINI_API_KEY is not configured on the server.");
        }

        String url = GEMINI_API_BASE + GEMINI_MODEL + ":streamGenerateContent?alt=sse";

        String json = "{\"system_instruction\":{\"parts\":[{\"text\":\""
                + escapeJson(SYSTEM_PROMPT) + "\"}]},"
                + "\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\""
                + escapeJson(message) + "\"}]}],"
                + "\"generationConfig\":{\"maxOutputTokens\":" + GEMINI_MAX_TOKENS + "}}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", geminiApiKey)
                .timeout(Duration.ofMinutes(2))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response = httpClient.send(
                request, HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            try (InputStream body = response.body()) {
                String errorText = new String(body.readAllBytes(), StandardCharsets.UTF_8);
                String parsedError = extractJsonString(errorText, "message");
                if (parsedError != null && !parsedError.isBlank()) {
                    throw new IOException("Gemini API error (HTTP " + response.statusCode() + "): " + parsedError);
                }
            }
            throw new IOException("Gemini API returned HTTP " + response.statusCode());
        }

        return response;
    }

    private void readGeminiStream(InputStream responseBody, Consumer<String> onToken) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(responseBody, StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }

                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }

                String error = extractJsonString(data, "message");
                if (data.contains("\"error\"") && error != null && !error.isEmpty()) {
                    throw new IOException("Gemini API error: " + error);
                }

                // Skip internal thought chunks if a model ever sends them
                if (data.contains("\"thought\":true") || data.contains("\"thought\": true")) {
                    continue;
                }

                int searchFrom = 0;
                while (true) {
                    JsonMatch match = extractJsonStringFrom(data, "text", searchFrom);
                    if (match == null) {
                        break;
                    }
                    if (!match.value().isEmpty()) {
                        onToken.accept(match.value());
                    }
                    searchFrom = match.endIndex();
                }
            }
        }
    }

    // --- Helpers ---
    private static String envOrDefault(String name, String fallback) {
        String val = System.getenv(name);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }

    private static int parsePositiveInt(String val, int fallback) {
        if (val == null || val.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Escapes special characters so a string can be safely placed inside JSON.
     */
    public static String escapeJson(String value) {
        if (value == null) {
            return "";
        }

        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    public static String extractJsonString(String json, String fieldName) {
        JsonMatch match = extractJsonStringFrom(json, fieldName, 0);
        return match == null ? null : match.value();
    }

    private record JsonMatch(String value, int endIndex) {}

    /**
     * Tiny dependency-free helper to read a string field from JSON starting at an index.
     * Supports standard JSON escape sequences including \\n, \\", and \\uXXXX.
     */
    private static JsonMatch extractJsonStringFrom(String json, String fieldName, int fromIndex) {
        if (json == null || fieldName == null || fromIndex >= json.length()) {
            return null;
        }

        String needle = "\"" + fieldName + "\"";
        int idx = fromIndex;

        while (true) {
            int keyPos = json.indexOf(needle, idx);
            if (keyPos == -1) {
                return null;
            }

            int pos = keyPos + needle.length();
            while (pos < json.length() && Character.isWhitespace(json.charAt(pos))) {
                pos++;
            }

            if (pos >= json.length() || json.charAt(pos) != ':') {
                idx = pos;
                continue;
            }
            pos++;

            while (pos < json.length() && Character.isWhitespace(json.charAt(pos))) {
                pos++;
            }

            if (pos >= json.length() || json.charAt(pos) != '"') {
                idx = pos;
                continue;
            }
            pos++; // Move past opening quote

            StringBuilder value = new StringBuilder();
            boolean escaped = false;

            for (int i = pos; i < json.length(); i++) {
                char c = json.charAt(i);
                if (escaped) {
                    switch (c) {
                        case 'n' -> value.append('\n');
                        case 'r' -> value.append('\r');
                        case 't' -> value.append('\t');
                        case 'b' -> value.append('\b');
                        case 'f' -> value.append('\f');
                        case '"' -> value.append('"');
                        case '\\' -> value.append('\\');
                        case '/' -> value.append('/');
                        case 'u' -> {
                            if (i + 4 < json.length()) {
                                String hex = json.substring(i + 1, i + 5);
                                try {
                                    value.append((char) Integer.parseInt(hex, 16));
                                    i += 4;
                                } catch (NumberFormatException ignored) {
                                    value.append("\\u").append(hex);
                                    i += 4;
                                }
                            } else {
                                value.append('u');
                            }
                        }
                        default -> value.append(c);
                    }
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    return new JsonMatch(value.toString(), i + 1);
                } else {
                    value.append(c);
                }
            }

            return null;
        }
    }
}
