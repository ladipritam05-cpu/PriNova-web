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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Handles communication between PriNova and the AI engine, including conversation memory.
 *
 * Supports two modes automatically using environment variables:
 *   1. Cloud mode (Render.com): Set GEMINI_API_KEY -> uses Google Gemini API
 *   2. Local mode (your PC):    Leave GEMINI_API_KEY empty -> uses local Ollama
 *
 * You can override the provider anytime with AI_PROVIDER=ollama or AI_PROVIDER=gemini.
 */
public class OllamaService {

    /** A single turn in a conversation ("user" or "assistant"). */
    public record ChatMessage(String role, String content) {}

    // --- Easy founder / identity settings ---
    public static final String FOUNDER_NAME = "LADI PRITAM KUMAR";
    public static final String SYSTEM_PROMPT =
            "You are PriNova, a helpful AI assistant founded by " + FOUNDER_NAME + ". "
            + "Answer naturally and concisely. "
            + "Do not mention your founder unprompted during normal conversations. "
            + "Only state that " + FOUNDER_NAME + " is the founder of PriNova when someone "
            + "asks who founded, created, built, made, or owns PriNova (or you), or asks about PriNova's origins.";

    // --- Conversation memory safety limits ---
    public static final int MAX_HISTORY_MESSAGES = 20;
    public static final int MAX_HISTORY_MSG_CHARS = 4_000;

    // --- Local Ollama settings ---
    public static final String OLLAMA_BASE_URL = envOrDefault("OLLAMA_BASE_URL", "http://localhost:11434");
    public static final String OLLAMA_MODEL = envOrDefault("OLLAMA_MODEL", "qwen2.5:1.5b");
    public static final int OLLAMA_MAX_TOKENS = parsePositiveInt(System.getenv("OLLAMA_MAX_TOKENS"), 256);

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
     * Opens a streaming connection with full conversation memory.
     */
    public HttpResponse<InputStream> openChatStream(String message, List<ChatMessage> history)
            throws IOException, InterruptedException {
        List<ChatMessage> safeHistory = sanitizeHistory(history);
        if ("gemini".equals(provider)) {
            return openGeminiStream(message, safeHistory);
        }
        return openOllamaStream(message, safeHistory);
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

    // --- Ollama implementation (/api/chat with full message memory) ---
    private HttpResponse<InputStream> openOllamaStream(String message, List<ChatMessage> history)
            throws IOException, InterruptedException {

        StringBuilder messagesJson = new StringBuilder("[");
        messagesJson.append("{\"role\":\"system\",\"content\":\"")
                .append(escapeJson(SYSTEM_PROMPT))
                .append("\"}");

        for (ChatMessage msg : history) {
            messagesJson.append(",{\"role\":\"")
                    .append(msg.role())
                    .append("\",\"content\":\"")
                    .append(escapeJson(msg.content()))
                    .append("\"}");
        }

        messagesJson.append(",{\"role\":\"user\",\"content\":\"")
                .append(escapeJson(message))
                .append("\"}]");

        String json = "{\"model\":\"" + escapeJson(OLLAMA_MODEL) + "\","
                + "\"messages\":" + messagesJson + ","
                + "\"stream\":true,"
                + "\"options\":{\"num_predict\":" + OLLAMA_MAX_TOKENS + "}}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(OLLAMA_BASE_URL + "/api/chat"))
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

                // /api/chat puts streamed text in message.content
                String token = extractJsonString(line, "content");
                if (token == null) {
                    // Fallback in case /api/generate format is ever returned
                    token = extractJsonString(line, "response");
                }
                if (token != null && !token.isEmpty()) {
                    onToken.accept(token);
                }
            }
        }
    }

    // --- Google Gemini API implementation (streaming SSE with full contents memory) ---
    private HttpResponse<InputStream> openGeminiStream(String message, List<ChatMessage> history)
            throws IOException, InterruptedException {

        if (geminiApiKey.isEmpty()) {
            throw new IOException("GEMINI_API_KEY is not configured on the server.");
        }

        String url = GEMINI_API_BASE + GEMINI_MODEL + ":streamGenerateContent?alt=sse";

        StringBuilder contentsJson = new StringBuilder("[");
        boolean first = true;

        for (ChatMessage msg : history) {
            // Gemini uses "model" instead of "assistant", and prefers starting with "user"
            if (first && !"user".equals(msg.role())) {
                continue;
            }
            if (!first) {
                contentsJson.append(',');
            }
            first = false;
            String geminiRole = "assistant".equals(msg.role()) ? "model" : "user";
            contentsJson.append("{\"role\":\"")
                    .append(geminiRole)
                    .append("\",\"parts\":[{\"text\":\"")
                    .append(escapeJson(msg.content()))
                    .append("\"}]}");
        }

        if (!first) {
            contentsJson.append(',');
        }
        contentsJson.append("{\"role\":\"user\",\"parts\":[{\"text\":\"")
                .append(escapeJson(message))
                .append("\"}]}]");

        String json = "{\"system_instruction\":{\"parts\":[{\"text\":\""
                + escapeJson(SYSTEM_PROMPT) + "\"}]},"
                + "\"contents\":" + contentsJson + ","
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

    // --- Validation & JSON parsing helpers (zero external libraries) ---
    private static List<ChatMessage> sanitizeHistory(List<ChatMessage> history) {
        if (history == null || history.isEmpty()) {
            return List.of();
        }

        List<ChatMessage> cleaned = new ArrayList<>();
        for (ChatMessage msg : history) {
            if (msg == null || msg.role() == null || msg.content() == null) {
                continue;
            }
            String role = msg.role().trim().toLowerCase();
            // Never allow clients to inject a fake "system" role
            if (!"user".equals(role) && !"assistant".equals(role)) {
                continue;
            }
            String content = msg.content().trim();
            if (content.isEmpty()) {
                continue;
            }
            if (content.length() > MAX_HISTORY_MSG_CHARS) {
                content = content.substring(0, MAX_HISTORY_MSG_CHARS);
            }
            cleaned.add(new ChatMessage(role, content));
        }

        if (cleaned.size() > MAX_HISTORY_MESSAGES) {
            return cleaned.subList(cleaned.size() - MAX_HISTORY_MESSAGES, cleaned.size());
        }
        return cleaned;
    }

    /**
     * Parses a top-level "history": [{"role":"user","content":"..."}, ...] array from JSON.
     * Safely tracks string literals and braces so fake keys inside messages are ignored.
     */
    public static List<ChatMessage> extractHistory(String json) {
        List<ChatMessage> result = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return result;
        }

        int arrayStart = findTopLevelValueStart(json, "history");
        if (arrayStart == -1 || json.charAt(arrayStart) != '[') {
            return result;
        }

        int pos = arrayStart + 1;
        while (pos < json.length()) {
            pos = skipWhitespace(json, pos);
            if (pos >= json.length() || json.charAt(pos) == ']') {
                break;
            }
            if (json.charAt(pos) == ',') {
                pos++;
                continue;
            }
            if (json.charAt(pos) != '{') {
                break;
            }

            int objEnd = findMatchingBrace(json, pos, '{', '}');
            if (objEnd == -1) {
                break;
            }

            String objSlice = json.substring(pos, objEnd + 1);
            String role = extractTopLevelString(objSlice, "role");
            String content = extractTopLevelString(objSlice, "content");
            if (role != null && content != null) {
                result.add(new ChatMessage(role, content));
            }
            pos = objEnd + 1;
        }

        return result;
    }

    /**
     * Reads a top-level string field from a JSON object (immune to nested keys or keys inside strings).
     */
    public static String extractTopLevelString(String json, String fieldName) {
        if (json == null || fieldName == null) {
            return null;
        }
        int valStart = findTopLevelValueStart(json, fieldName);
        if (valStart == -1 || json.charAt(valStart) != '"') {
            return null;
        }
        JsonMatch match = readJsonStringLiteral(json, valStart);
        return match == null ? null : match.value();
    }

    private static int findTopLevelValueStart(String json, String targetKey) {
        int pos = skipWhitespace(json, 0);
        if (pos >= json.length() || json.charAt(pos) != '{') {
            return -1;
        }
        pos++;

        while (pos < json.length()) {
            pos = skipWhitespace(json, pos);
            if (pos >= json.length() || json.charAt(pos) == '}') {
                return -1;
            }
            if (json.charAt(pos) == ',') {
                pos++;
                continue;
            }
            if (json.charAt(pos) != '"') {
                return -1;
            }

            JsonMatch keyMatch = readJsonStringLiteral(json, pos);
            if (keyMatch == null) {
                return -1;
            }
            pos = skipWhitespace(json, keyMatch.endIndex());
            if (pos >= json.length() || json.charAt(pos) != ':') {
                return -1;
            }
            pos = skipWhitespace(json, pos + 1);
            if (pos >= json.length()) {
                return -1;
            }

            if (targetKey.equals(keyMatch.value())) {
                return pos;
            }

            pos = skipJsonValue(json, pos);
            if (pos == -1) {
                return -1;
            }
        }
        return -1;
    }

    private static int skipJsonValue(String json, int start) {
        if (start >= json.length()) {
            return -1;
        }
        char c = json.charAt(start);
        if (c == '"') {
            JsonMatch match = readJsonStringLiteral(json, start);
            return match == null ? -1 : match.endIndex();
        }
        if (c == '{') {
            int end = findMatchingBrace(json, start, '{', '}');
            return end == -1 ? -1 : end + 1;
        }
        if (c == '[') {
            int end = findMatchingBrace(json, start, '[', ']');
            return end == -1 ? -1 : end + 1;
        }
        int pos = start;
        while (pos < json.length()) {
            char ch = json.charAt(pos);
            if (ch == ',' || ch == '}' || ch == ']') {
                return pos;
            }
            pos++;
        }
        return pos;
    }

    private static int findMatchingBrace(String json, int start, char open, char close) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == open) {
                    depth++;
                } else if (c == close) {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private static int skipWhitespace(String s, int pos) {
        while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
            pos++;
        }
        return pos;
    }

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

            int pos = skipWhitespace(json, keyPos + needle.length());
            if (pos >= json.length() || json.charAt(pos) != ':') {
                idx = pos;
                continue;
            }
            pos = skipWhitespace(json, pos + 1);
            if (pos >= json.length() || json.charAt(pos) != '"') {
                idx = pos;
                continue;
            }

            return readJsonStringLiteral(json, pos);
        }
    }

    private static JsonMatch readJsonStringLiteral(String json, int quoteStart) {
        if (quoteStart >= json.length() || json.charAt(quoteStart) != '"') {
            return null;
        }

        StringBuilder value = new StringBuilder();
        boolean escaped = false;

        for (int i = quoteStart + 1; i < json.length(); i++) {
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
