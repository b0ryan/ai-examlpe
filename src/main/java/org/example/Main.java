package org.example;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

public class Main {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        AppConfig config = AppConfig.fromEnv();
        DatabaseInitializer.initialize(config);

        HttpServer server = HttpServer.create(new InetSocketAddress(config.port()), 0);
        server.createContext("/api", new ApiHandler(config));
        server.setExecutor(Executors.newFixedThreadPool(10));
        server.start();
        System.out.println("Lottery API started on port " + config.port());
    }

    record AppConfig(String dbUrl, String dbUser, String dbPassword, int port) {
        static AppConfig fromEnv() {
            String dbHost = env("DB_HOST", "localhost");
            String dbPort = env("DB_PORT", "5432");
            String dbName = env("DB_NAME", "lottery");
            String dbUser = env("DB_USER", "lottery");
            String dbPassword = env("DB_PASSWORD", "lottery");
            int appPort = Integer.parseInt(env("APP_PORT", "8080"));
            String dbUrl = "jdbc:postgresql://" + dbHost + ":" + dbPort + "/" + dbName;
            return new AppConfig(dbUrl, dbUser, dbPassword, appPort);
        }
    }

    static String env(String key, String defaultValue) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    static class DatabaseInitializer {
        static void initialize(AppConfig config) throws SQLException {
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE IF NOT EXISTS users (
                            id BIGSERIAL PRIMARY KEY,
                            username VARCHAR(100) UNIQUE NOT NULL,
                            password_hash VARCHAR(255) NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS draws (
                            id BIGSERIAL PRIMARY KEY,
                            title VARCHAR(255) NOT NULL,
                            status VARCHAR(30) NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS draw_results (
                            id BIGSERIAL PRIMARY KEY,
                            draw_id BIGINT UNIQUE NOT NULL REFERENCES draws(id) ON DELETE CASCADE,
                            combination VARCHAR(100) NOT NULL,
                            generated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS tickets (
                            id BIGSERIAL PRIMARY KEY,
                            user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                            draw_id BIGINT NOT NULL REFERENCES draws(id) ON DELETE CASCADE,
                            numbers VARCHAR(100) NOT NULL,
                            status VARCHAR(20) NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS invoices (
                            id BIGSERIAL PRIMARY KEY,
                            ticket_id BIGINT UNIQUE NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                            amount NUMERIC(10,2) NOT NULL,
                            status VARCHAR(20) NOT NULL,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS auth_tokens (
                            token VARCHAR(255) PRIMARY KEY,
                            user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                            expires_at TIMESTAMPTZ NOT NULL
                        )
                        """);
            }
        }
    }

    static class ApiHandler implements HttpHandler {
        private final AppConfig config;

        ApiHandler(AppConfig config) {
            this.config = config;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath().replaceFirst("^/api", "");

                if ("GET".equals(method) && "/health".equals(path)) {
                    json(exchange, 200, Map.of("status", "ok"));
                    return;
                }

                if ("POST".equals(method) && "/auth/register".equals(path)) {
                    handleRegister(exchange);
                    return;
                }
                if ("POST".equals(method) && "/auth/login".equals(path)) {
                    handleLogin(exchange);
                    return;
                }
                if ("POST".equals(method) && "/draws".equals(path)) {
                    Long userId = requireAuth(exchange);
                    if (userId == null) return;
                    handleCreateDraw(exchange);
                    return;
                }
                if ("GET".equals(method) && "/draws/active".equals(path)) {
                    handleActiveDraws(exchange);
                    return;
                }
                if ("POST".equals(method) && "/tickets".equals(path)) {
                    Long userId = requireAuth(exchange);
                    if (userId == null) return;
                    handleCreateTicket(exchange, userId);
                    return;
                }
                if ("GET".equals(method) && "/tickets/my".equals(path)) {
                    Long userId = requireAuth(exchange);
                    if (userId == null) return;
                    handleMyTickets(exchange, userId);
                    return;
                }
                if ("POST".equals(method) && path.matches("/draws/\\d+/generate-result")) {
                    Long userId = requireAuth(exchange);
                    if (userId == null) return;
                    long drawId = Long.parseLong(path.split("/")[2]);
                    handleGenerateResult(exchange, drawId);
                    return;
                }
                if ("GET".equals(method) && path.matches("/tickets/\\d+/result")) {
                    Long userId = requireAuth(exchange);
                    if (userId == null) return;
                    long ticketId = Long.parseLong(path.split("/")[2]);
                    handleTicketResult(exchange, userId, ticketId);
                    return;
                }

                json(exchange, 404, Map.of("error", "Endpoint not found"));
            } catch (Exception e) {
                e.printStackTrace();
                json(exchange, 500, Map.of("error", "Internal server error"));
            }
        }

        private void handleRegister(HttpExchange exchange) throws Exception {
            Map<String, Object> body = readJson(exchange);
            String username = value(body, "username");
            String password = value(body, "password");
            if (username == null || password == null || username.isBlank() || password.isBlank()) {
                json(exchange, 400, Map.of("error", "username and password are required"));
                return;
            }

            String hash = sha256(password);
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         INSERT INTO users(username, password_hash) VALUES(?, ?)
                         """)) {
                ps.setString(1, username);
                ps.setString(2, hash);
                ps.executeUpdate();
            } catch (SQLException e) {
                if (e.getMessage().toLowerCase(Locale.ROOT).contains("unique")) {
                    json(exchange, 409, Map.of("error", "User already exists"));
                    return;
                }
                throw e;
            }

            json(exchange, 201, Map.of("message", "User created"));
        }

        private void handleLogin(HttpExchange exchange) throws Exception {
            Map<String, Object> body = readJson(exchange);
            String username = value(body, "username");
            String password = value(body, "password");
            if (username == null || password == null) {
                json(exchange, 400, Map.of("error", "username and password are required"));
                return;
            }

            Long userId = null;
            String storedHash = null;
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT id, password_hash FROM users WHERE username = ?
                         """)) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        userId = rs.getLong("id");
                        storedHash = rs.getString("password_hash");
                    }
                }
            }

            if (userId == null || !sha256(password).equals(storedHash)) {
                json(exchange, 401, Map.of("error", "Invalid credentials"));
                return;
            }

            String token = UUID.randomUUID().toString();
            Instant expiresAt = Instant.now().plus(24, ChronoUnit.HOURS);
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         INSERT INTO auth_tokens(token, user_id, expires_at) VALUES(?, ?, ?)
                         """)) {
                ps.setString(1, token);
                ps.setLong(2, userId);
                ps.setTimestamp(3, Timestamp.from(expiresAt));
                ps.executeUpdate();
            }

            json(exchange, 200, Map.of("token", token, "expiresAt", expiresAt.toString()));
        }

        private void handleCreateDraw(HttpExchange exchange) throws Exception {
            Map<String, Object> body = readJson(exchange);
            String title = value(body, "title");
            if (title == null || title.isBlank()) {
                json(exchange, 400, Map.of("error", "title is required"));
                return;
            }

            Long drawId;
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         INSERT INTO draws(title, status) VALUES(?, 'ACTIVE') RETURNING id
                         """)) {
                ps.setString(1, title);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    drawId = rs.getLong("id");
                }
            }

            json(exchange, 201, Map.of("id", drawId, "title", title, "status", "ACTIVE"));
        }

        private void handleActiveDraws(HttpExchange exchange) throws Exception {
            List<Map<String, Object>> draws = new ArrayList<>();
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT id, title, status, created_at FROM draws WHERE status = 'ACTIVE' ORDER BY id DESC
                         """);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    draws.add(Map.of(
                            "id", rs.getLong("id"),
                            "title", rs.getString("title"),
                            "status", rs.getString("status"),
                            "createdAt", String.valueOf(rs.getObject("created_at"))
                    ));
                }
            }

            json(exchange, 200, Map.of("items", draws));
        }

        private void handleCreateTicket(HttpExchange exchange, long userId) throws Exception {
            Map<String, Object> body = readJson(exchange);
            Long drawId = toLong(body.get("drawId"));
            @SuppressWarnings("unchecked")
            List<Integer> numbers = (List<Integer>) body.get("numbers");
            Double paymentAmount = toDouble(body.get("paymentAmount"));

            if (drawId == null || numbers == null || paymentAmount == null) {
                json(exchange, 400, Map.of("error", "drawId, numbers, paymentAmount are required"));
                return;
            }

            String error = validateNumbers(numbers);
            if (error != null) {
                json(exchange, 400, Map.of("error", error));
                return;
            }

            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword())) {
                conn.setAutoCommit(false);
                try {
                    if (!drawIsActive(conn, drawId)) {
                        json(exchange, 409, Map.of("error", "Draw is not active"));
                        conn.rollback();
                        return;
                    }

                    Long ticketId;
                    try (PreparedStatement createTicket = conn.prepareStatement("""
                            INSERT INTO tickets(user_id, draw_id, numbers, status)
                            VALUES(?, ?, ?, 'PENDING')
                            RETURNING id
                            """)) {
                        createTicket.setLong(1, userId);
                        createTicket.setLong(2, drawId);
                        createTicket.setString(3, toCsv(numbers));
                        try (ResultSet rs = createTicket.executeQuery()) {
                            rs.next();
                            ticketId = rs.getLong("id");
                        }
                    }

                    try (PreparedStatement createInvoice = conn.prepareStatement("""
                            INSERT INTO invoices(ticket_id, amount, status) VALUES(?, ?, 'PAID')
                            """)) {
                        createInvoice.setLong(1, ticketId);
                        createInvoice.setDouble(2, paymentAmount);
                        createInvoice.executeUpdate();
                    }

                    conn.commit();
                    json(exchange, 201, Map.of(
                            "ticketId", ticketId,
                            "drawId", drawId,
                            "status", "PENDING",
                            "invoiceStatus", "PAID"
                    ));
                } catch (Exception ex) {
                    conn.rollback();
                    throw ex;
                }
            }
        }

        private void handleMyTickets(HttpExchange exchange, long userId) throws Exception {
            List<Map<String, Object>> tickets = new ArrayList<>();
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT t.id, t.draw_id, t.numbers, t.status, d.title
                         FROM tickets t
                         JOIN draws d ON d.id = t.draw_id
                         WHERE t.user_id = ?
                         ORDER BY t.id DESC
                         """)) {
                ps.setLong(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        tickets.add(Map.of(
                                "ticketId", rs.getLong("id"),
                                "drawId", rs.getLong("draw_id"),
                                "drawTitle", rs.getString("title"),
                                "numbers", parseCsv(rs.getString("numbers")),
                                "status", rs.getString("status")
                        ));
                    }
                }
            }
            json(exchange, 200, Map.of("items", tickets));
        }

        private void handleGenerateResult(HttpExchange exchange, long drawId) throws Exception {
            List<Integer> combination = generateCombination();
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword())) {
                conn.setAutoCommit(false);
                try {
                    String drawStatus = drawStatus(conn, drawId);
                    if (drawStatus == null) {
                        json(exchange, 404, Map.of("error", "Draw not found"));
                        conn.rollback();
                        return;
                    }
                    if (!"ACTIVE".equals(drawStatus)) {
                        json(exchange, 409, Map.of("error", "Result already generated or draw closed"));
                        conn.rollback();
                        return;
                    }

                    try (PreparedStatement saveResult = conn.prepareStatement("""
                            INSERT INTO draw_results(draw_id, combination) VALUES(?, ?)
                            """)) {
                        saveResult.setLong(1, drawId);
                        saveResult.setString(2, toCsv(combination));
                        saveResult.executeUpdate();
                    }

                    try (PreparedStatement updateDraw = conn.prepareStatement("""
                            UPDATE draws SET status = 'RESULT_READY' WHERE id = ?
                            """)) {
                        updateDraw.setLong(1, drawId);
                        updateDraw.executeUpdate();
                    }

                    Set<Integer> winning = Set.copyOf(combination);
                    try (PreparedStatement selectTickets = conn.prepareStatement("""
                            SELECT id, numbers FROM tickets WHERE draw_id = ?
                            """)) {
                        selectTickets.setLong(1, drawId);
                        try (ResultSet rs = selectTickets.executeQuery()) {
                            while (rs.next()) {
                                long ticketId = rs.getLong("id");
                                Set<Integer> ticketNumbers = Set.copyOf(parseCsv(rs.getString("numbers")));
                                String status = ticketNumbers.equals(winning) ? "WIN" : "LOSE";
                                try (PreparedStatement updateTicket = conn.prepareStatement("""
                                        UPDATE tickets SET status = ? WHERE id = ?
                                        """)) {
                                    updateTicket.setString(1, status);
                                    updateTicket.setLong(2, ticketId);
                                    updateTicket.executeUpdate();
                                }
                            }
                        }
                    }

                    conn.commit();
                    json(exchange, 200, Map.of(
                            "drawId", drawId,
                            "status", "RESULT_READY",
                            "winningCombination", combination
                    ));
                } catch (Exception ex) {
                    conn.rollback();
                    throw ex;
                }
            }
        }

        private void handleTicketResult(HttpExchange exchange, long userId, long ticketId) throws Exception {
            Map<String, Object> result = new LinkedHashMap<>();
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT t.id, t.user_id, t.draw_id, t.numbers, t.status, d.status AS draw_status, dr.combination
                         FROM tickets t
                         JOIN draws d ON d.id = t.draw_id
                         LEFT JOIN draw_results dr ON dr.draw_id = t.draw_id
                         WHERE t.id = ?
                         """)) {
                ps.setLong(1, ticketId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        json(exchange, 404, Map.of("error", "Ticket not found"));
                        return;
                    }
                    if (rs.getLong("user_id") != userId) {
                        json(exchange, 403, Map.of("error", "Forbidden"));
                        return;
                    }

                    result.put("ticketId", rs.getLong("id"));
                    result.put("drawId", rs.getLong("draw_id"));
                    result.put("ticketNumbers", parseCsv(rs.getString("numbers")));
                    result.put("drawStatus", rs.getString("draw_status"));
                    result.put("ticketStatus", rs.getString("status"));
                    String combination = rs.getString("combination");
                    result.put("winningCombination", combination == null ? Collections.emptyList() : parseCsv(combination));
                }
            }
            json(exchange, 200, result);
        }

        private Long requireAuth(HttpExchange exchange) throws Exception {
            String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
            if (authHeader == null || !authHeader.startsWith("Bearer ")) {
                json(exchange, 401, Map.of("error", "Missing bearer token"));
                return null;
            }
            String token = authHeader.substring("Bearer ".length()).trim();
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT user_id, expires_at FROM auth_tokens WHERE token = ?
                         """)) {
                ps.setString(1, token);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        json(exchange, 401, Map.of("error", "Invalid token"));
                        return null;
                    }
                    Timestamp expiresAtTs = rs.getTimestamp("expires_at");
                    Instant expiresAt = expiresAtTs.toInstant();
                    if (expiresAt.isBefore(Instant.now())) {
                        json(exchange, 401, Map.of("error", "Token expired"));
                        return null;
                    }
                    return rs.getLong("user_id");
                }
            }
        }

        private static boolean drawIsActive(Connection conn, long drawId) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT 1 FROM draws WHERE id = ? AND status = 'ACTIVE'
                    """)) {
                ps.setLong(1, drawId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }

        private static String drawStatus(Connection conn, long drawId) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT status FROM draws WHERE id = ?
                    """)) {
                ps.setLong(1, drawId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString("status") : null;
                }
            }
        }
    }

    static String validateNumbers(List<Integer> numbers) {
        if (numbers.size() != 5) {
            return "Exactly 5 numbers are required";
        }
        Set<Integer> unique = Set.copyOf(numbers);
        if (unique.size() != 5) {
            return "Numbers must be unique";
        }
        for (Integer n : numbers) {
            if (n == null || n < 1 || n > 36) {
                return "Numbers must be between 1 and 36";
            }
        }
        return null;
    }

    static List<Integer> generateCombination() {
        List<Integer> pool = new ArrayList<>();
        for (int i = 1; i <= 36; i++) {
            pool.add(i);
        }
        Collections.shuffle(pool);
        List<Integer> winning = new ArrayList<>(pool.subList(0, 5));
        Collections.sort(winning);
        return winning;
    }

    static String toCsv(List<Integer> numbers) {
        return numbers.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
    }

    static List<Integer> parseCsv(String csv) {
        if (csv == null || csv.isBlank()) return Collections.emptyList();
        return Arrays.stream(csv.split(",")).map(String::trim).map(Integer::parseInt).toList();
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    static Map<String, Object> readJson(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] raw = in.readAllBytes();
            if (raw.length == 0) return new HashMap<>();
            return MAPPER.readValue(raw, new TypeReference<>() {
            });
        }
    }

    static void json(HttpExchange exchange, int code, Object body) throws IOException {
        byte[] data = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, data.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(data);
        }
    }

    static String value(Map<String, Object> body, String key) {
        Object val = body.get(key);
        return val == null ? null : String.valueOf(val);
    }

    static Long toLong(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) return n.longValue();
        return Long.parseLong(String.valueOf(value));
    }

    static Double toDouble(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) return n.doubleValue();
        return Double.parseDouble(String.valueOf(value));
    }
}