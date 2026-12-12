import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JarvisServer {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    // Rolling conversation memory
    private static final List<String> CHAT_HISTORY = new ArrayList<>();
    private static final int MAX_HISTORY_TURNS = 10;

    // Optional URL for the browser to open (YouTube, Calendar, etc.)
    private static volatile String pendingActionUrl = null;

    public static void main(String[] args) throws IOException {
        // Automatically stop any previous JarvisServer instance holding port 8080
        try {
            HttpRequest shutdownReq = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:8080/api/shutdown"))
                    .timeout(Duration.ofSeconds(1))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            CLIENT.send(shutdownReq, HttpResponse.BodyHandlers.discarding());
            Thread.sleep(300);
        } catch (Exception ignored) {
            // No previous server running
        }

        // Bind to all interfaces so both http://localhost:8080 and http://127.0.0.1:8080 work
        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);

        // Health check endpoint
        server.createContext("/api/hello", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            sendJson(exchange, 200, "{\"message\":\"JARVIS v2.1 Backend Online.\"}");
        });

        // Graceful handover endpoint for restarts
        server.createContext("/api/shutdown", exchange -> {
            addCorsHeaders(exchange);
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 200, "{\"status\":\"Shutting down previous instance.\"}");
                new Thread(() -> {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                    }
                    System.exit(0);
                }).start();
            } else {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
            }
        });

        // Main AI & Tool-Calling endpoint
        server.createContext("/api/chat", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Use POST for chat.\"}");
                return;
            }

            try {
                String body;
                try (InputStream input = exchange.getRequestBody()) {
                    body = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                }

                String message = extractJsonString(body, "message");
                if (message == null || message.isBlank()) {
                    sendJson(exchange, 400, "{\"error\":\"Please enter a message.\"}");
                    return;
                }

                System.out.println("[USER] " + message);

                String imageBase64 = extractJsonString(body, "imageBase64");
                boolean clientMode = body.contains("\"clientMode\":true");

                String apiKey = System.getenv("GEMINI_API_KEY");
                if (apiKey == null || apiKey.isBlank()) {
                    sendJson(exchange, 500, "{\"error\":\"GEMINI_API_KEY is not configured in environment variables.\"}");
                    return;
                }

                pendingActionUrl = null;
                String reply = askGeminiWithTools(message, imageBase64, clientMode, apiKey.trim());
                System.out.println("[JARVIS] " + reply);

                String jsonResponse = "{\"reply\":\"" + escapeJson(reply) + "\""
                        + (pendingActionUrl != null
                        ? ",\"actionUrl\":\"" + escapeJson(pendingActionUrl) + "\""
                        : "")
                        + "}";

                sendJson(exchange, 200, jsonResponse);

            } catch (Exception e) {
                e.printStackTrace();
                sendJson(exchange, 500, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
            }
        });

        server.start();
        System.out.println("JARVIS v2.1 Backend started at http://localhost:8080");
    }

    private static String askGeminiWithTools(
            String userMessage, String imageBase64, boolean clientMode, String apiKey)
            throws IOException, InterruptedException {

        List<String> backupHistory;
        synchronized (CHAT_HISTORY) {
            backupHistory = new ArrayList<>(CHAT_HISTORY);
            CHAT_HISTORY.add("{\"role\":\"user\",\"parts\":[{\"text\":\"" + escapeJson(userMessage) + "\"}]}");
            trimHistory();
        }

        try {
            // First pass: check if Gemini wants to call a tool or reply directly
            String responseBody = callGeminiApi(apiKey, imageBase64, clientMode);

            if (responseBody.contains("\"functionCall\"")) {
                String funcName = extractFunctionName(responseBody);
                System.out.println("[TOOL] Executing: " + funcName);
                String toolResult = executeTool(funcName, responseBody);

                synchronized (CHAT_HISTORY) {
                    CHAT_HISTORY.add("{\"role\":\"model\",\"parts\":[{\"text\":\"[Executed tool: " + escapeJson(funcName) + "]\"}]}");
                    CHAT_HISTORY.add("{\"role\":\"user\",\"parts\":[{\"text\":\"Tool result for " + escapeJson(funcName) + ": "
                            + escapeJson(toolResult) + ". Summarize this clearly.\"}]}");
                    trimHistory();
                }

                // Second pass: generate natural spoken summary
                responseBody = callGeminiApi(apiKey, null, clientMode);
            }

            String reply = extractLastText(responseBody);
            if (reply == null || reply.isBlank()) {
                reply = clientMode ? "Task completed." : "Task completed, Sir.";
            }

            synchronized (CHAT_HISTORY) {
                CHAT_HISTORY.add("{\"role\":\"model\",\"parts\":[{\"text\":\"" + escapeJson(reply) + "\"}]}");
                trimHistory();
            }

            return reply;

        } catch (Exception e) {
            // Roll back failed turn so CHAT_HISTORY stays strictly alternating user/model
            synchronized (CHAT_HISTORY) {
                CHAT_HISTORY.clear();
                CHAT_HISTORY.addAll(backupHistory);
            }
            throw e;
        }
    }

    private static String callGeminiApi(String apiKey, String imageBase64, boolean clientMode)
            throws IOException, InterruptedException {

        // Valid stable Gemini Flash model for tool-calling & multimodal tasks
        String model = "gemini-3.8-flash";
        String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";

        String persona = clientMode
                ? "You are JARVIS, a polite, executive AI representative speaking directly with a client on behalf of your developer. Never call the client 'Sir'; address them professionally, answer project questions clearly, and analyze any shared screen content accurately."
                : "You are JARVIS, an advanced personal AI assistant for business, stocks, meetings, YouTube, and screen analysis. Keep replies concise and clear so they sound natural when spoken aloud.";

        String toolsJson = "\"tools\":[{\"functionDeclarations\":["
                + "{\"name\":\"get_stock_price\",\"description\":\"Get live stock price for a ticker symbol (e.g. RELIANCE.NS, TCS.NS, AAPL, TSLA).\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":{\"symbol\":{\"type\":\"STRING\"}},\"required\":[\"symbol\"]}},"
                + "{\"name\":\"schedule_meeting\",\"description\":\"Create a Google Calendar meeting link with a title and client details.\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":{\"title\":{\"type\":\"STRING\"},\"details\":{\"type\":\"STRING\"}},\"required\":[\"title\"]}},"
                + "{\"name\":\"search_youtube\",\"description\":\"Search YouTube or play a video/tutorial/song on YouTube.\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":{\"query\":{\"type\":\"STRING\"}},\"required\":[\"query\"]}},"
                + "{\"name\":\"open_windows_app\",\"description\":\"Open a local Windows app: notepad, calc, or explorer.\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":{\"app\":{\"type\":\"STRING\"}},\"required\":[\"app\"]}}"
                + "]}]";

        List<String> turns;
        synchronized (CHAT_HISTORY) {
            turns = new ArrayList<>(CHAT_HISTORY);
        }

        // Strip data:image/...;base64, prefix if present and attach to latest user turn
        if (imageBase64 != null && !imageBase64.isBlank() && !turns.isEmpty()) {
            String mimeType = "image/jpeg";
            String cleanBase64 = imageBase64.trim();
            if (cleanBase64.startsWith("data:")) {
                int semiIdx = cleanBase64.indexOf(';');
                int commaIdx = cleanBase64.indexOf(',');
                if (semiIdx > 5) {
                    mimeType = cleanBase64.substring(5, semiIdx);
                }
                if (commaIdx != -1) {
                    cleanBase64 = cleanBase64.substring(commaIdx + 1);
                }
            }

            int lastIdx = turns.size() - 1;
            String lastTurn = turns.get(lastIdx);
            if (lastTurn.endsWith("]}")) {
                String withImage = lastTurn.substring(0, lastTurn.length() - 2)
                        + ",{\"inlineData\":{\"mimeType\":\"" + escapeJson(mimeType) + "\",\"data\":\"" + cleanBase64 + "\"}}]}";
                turns.set(lastIdx, withImage);
            }
        }

        String requestBody = "{"
                + "\"systemInstruction\":{\"parts\":[{\"text\":\"" + escapeJson(persona) + "\"}]},"
                + "\"contents\":[" + String.join(",", turns) + "],"
                + toolsJson
                + "}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String apiMsg = extractJsonString(response.body(), "message");
            System.err.println("Gemini HTTP " + response.statusCode() + ": " + response.body());
            throw new IOException("Gemini HTTP " + response.statusCode()
                    + (apiMsg != null ? ": " + apiMsg : ""));
        }
        return response.body();
    }

    // ======================================
    // TOOL EXECUTOR (Stocks, Meetings, YouTube, OS)
    // ======================================
    private static String executeTool(String funcName, String rawJson) {
        if ("get_stock_price".equals(funcName)) {
            String symbol = extractJsonString(rawJson, "symbol");
            return fetchStockPrice(symbol != null ? symbol.toUpperCase() : "AAPL");
        }
        if ("schedule_meeting".equals(funcName)) {
            String title = extractJsonString(rawJson, "title");
            String details = extractJsonString(rawJson, "details");
            pendingActionUrl = "https://calendar.google.com/calendar/render?action=TEMPLATE&text="
                    + URLEncoder.encode(title != null ? title : "Client Meeting", StandardCharsets.UTF_8)
                    + "&details=" + URLEncoder.encode(details != null ? details : "Scheduled by JARVIS", StandardCharsets.UTF_8);
            return "Prepared Google Calendar meeting invite for: " + title;
        }
        if ("search_youtube".equals(funcName)) {
            String query = extractJsonString(rawJson, "query");
            pendingActionUrl = "https://www.youtube.com/results?search_query="
                    + URLEncoder.encode(query != null ? query : "", StandardCharsets.UTF_8);
            return "Opened YouTube search results for: " + query;
        }
        if ("open_windows_app".equals(funcName)) {
            String app = extractJsonString(rawJson, "app");
            return launchWindowsApp(app);
        }
        return "Unknown tool: " + funcName;
    }

    private static String fetchStockPrice(String symbol) {
        try {
            String url = "https://query1.finance.yahoo.com/v8/finance/chart/"
                    + URLEncoder.encode(symbol, StandardCharsets.UTF_8) + "?interval=1d&range=1d";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0")
                    .GET().build();
            HttpResponse<String> res = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            Matcher m = Pattern.compile("\"regularMarketPrice\"\\s*:\\s*([0-9.]+)").matcher(res.body());
            if (m.find()) {
                return symbol + " current market price is " + m.group(1);
            }
            return "Could not find live price for " + symbol;
        } catch (Exception e) {
            return "Failed to fetch stock data for " + symbol;
        }
    }

    private static String launchWindowsApp(String app) {
        if (app == null) return "No app specified.";
        String target = switch (app.toLowerCase()) {
            case "notepad" -> "notepad.exe";
            case "calc", "calculator" -> "calc.exe";
            case "explorer" -> "explorer.exe";
            default -> null;
        };
        if (target == null) return "App not in allowlist: " + app;
        try {
            new ProcessBuilder(target).start();
            return "Launched " + target + " on your PC.";
        } catch (IOException e) {
            return "Failed to launch " + target;
        }
    }

    private static void trimHistory() {
        while (CHAT_HISTORY.size() > MAX_HISTORY_TURNS * 2) {
            CHAT_HISTORY.remove(0);
        }
    }

    private static String extractFunctionName(String json) {
        int fcIdx = json.indexOf("\"functionCall\"");
        if (fcIdx == -1) return null;
        return extractJsonString(json.substring(fcIdx), "name");
    }

    private static String extractLastText(String json) {
        Pattern p = Pattern.compile("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher m = p.matcher(json);
        String lastNonThought = null;
        String lastAny = null;
        while (m.find()) {
            String text = unescapeJson(m.group(1));
            lastAny = text;
            String prefix = json.substring(Math.max(0, m.start() - 35), m.start());
            if (!prefix.contains("\"thought\"")) {
                lastNonThought = text;
            }
        }
        return lastNonThought != null ? lastNonThought : lastAny;
    }

    private static String extractJsonString(String json, String key) {
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher matcher = pattern.matcher(json);
        return matcher.find() ? unescapeJson(matcher.group(1)) : null;
    }

    private static String unescapeJson(String value) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                result.append(c);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case '"' -> result.append('"');
                case '\\' -> result.append('\\');
                case '/' -> result.append('/');
                case 'n' -> result.append('\n');
                case 'r' -> result.append('\r');
                case 't' -> result.append('\t');
                default -> result.append(next);
            }
        }
        return result.toString();
    }

    private static String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static void sendJson(HttpExchange exchange, int status, String response) throws IOException {
        byte[] data = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, data.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(data);
        } finally {
            exchange.close();
        }
    }
}