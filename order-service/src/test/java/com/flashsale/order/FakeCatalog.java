package com.flashsale.order;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stands in for catalog-service's internal inventory API in order tests (JDK HTTP server, no extra library).
 * Keeps stock and prices in memory; can be made slow to test the read timeout.
 */
final class FakeCatalog {

    private static final Pattern PATH = Pattern.compile("/internal/inventory/(\\d+)/(reserve|release)");
    private static final Pattern QUANTITY = Pattern.compile("\"quantity\"\\s*:\\s*(\\d+)");
    private static final Pattern ORDER_ID = Pattern.compile("\"orderId\"\\s*:\\s*\"([0-9a-f-]{36})\"");
    /** A released reservation holds 0 units. */
    private static final int CLOSED = 0;

    private final HttpServer server;
    private final Map<Long, Integer> stock = new ConcurrentHashMap<>();
    private final Map<Long, BigDecimal> prices = new ConcurrentHashMap<>();
    /** "orderId/productId" -> units held, like catalog's reservations table (incident 015). */
    private final Map<String, Integer> reservations = new ConcurrentHashMap<>();
    private volatile long delayMillis;
    /** Extra delay for reserve calls only (incident 015: the reserve is slow, the release afterwards is not). */
    private volatile long reserveDelayMillis;
    /** The reserve is applied at once, but its answer comes this much later. */
    private volatile long reserveAnswerDelayMillis;
    /** Requests being handled right now; a test waits for 0 to see what a late request finally did. */
    private final AtomicInteger inFlight = new AtomicInteger();
    /** W3C trace context of the last request (OrderTracingIT): order-service must pass its trace on to catalog. */
    private volatile String lastTraceparent;
    /** +1 on every reset(): a slow request from an earlier test must not change the next test's stock. */
    private final AtomicLong generation = new AtomicLong();

    FakeCatalog() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/internal/inventory/", this::handle);
        // A thread pool, so a deliberately slow request does not block the requests of the next test.
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    void product(long id, String price, int available) {
        prices.put(id, new BigDecimal(price));
        stock.put(id, available);
    }

    int stock(long id) {
        return stock.get(id);
    }

    String lastTraceparent() {
        return lastTraceparent;
    }

    void delay(long millis) {
        delayMillis = millis;
    }

    void delayReserves(long millis) {
        reserveDelayMillis = millis;
    }

    void delayReserveAnswers(long millis) {
        reserveAnswerDelayMillis = millis;
    }

    /** Waits until every request that reached the fake has been handled (or the deadline passed). */
    void awaitIdle(long maxMillis) {
        long deadline = System.currentTimeMillis() + maxMillis;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            sleep(20);
        }
        if (inFlight.get() > 0) {
            throw new IllegalStateException(inFlight.get() + " request(s) still in flight after " + maxMillis + " ms");
        }
    }

    void reset() {
        generation.incrementAndGet();
        stock.clear();
        prices.clear();
        reservations.clear();
        delayMillis = 0;
        reserveDelayMillis = 0;
        reserveAnswerDelayMillis = 0;
        lastTraceparent = null;
    }

    private void handle(HttpExchange exchange) throws IOException {
        inFlight.incrementAndGet();
        try {
            handleCounted(exchange);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private void handleCounted(HttpExchange exchange) throws IOException {
        lastTraceparent = exchange.getRequestHeaders().getFirst("traceparent");
        long startedIn = generation.get();
        if (delayMillis > 0) {
            sleep(delayMillis);
        }
        if (reserveDelayMillis > 0 && exchange.getRequestURI().getPath().endsWith("/reserve")) {
            sleep(reserveDelayMillis);
        }
        if (startedIn != generation.get()) {
            // The client gave up long ago (read timeout) and the test that sent it has ended: touch nothing.
            respond(exchange, 503, "{\"status\":503}");
            return;
        }
        Matcher path = PATH.matcher(exchange.getRequestURI().getPath());
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Matcher quantity = QUANTITY.matcher(body);
        Matcher order = ORDER_ID.matcher(body);
        if (!path.matches() || !quantity.find() || !order.find()) {
            respond(exchange, 400, "{}");
            return;
        }
        long id = Long.parseLong(path.group(1));
        int qty = Integer.parseInt(quantity.group(1));
        String reservation = order.group(1) + "/" + id;
        if (path.group(2).equals("release")) {
            int released;
            synchronized (stock) { // same lock as reserve, so a release can't slip between its read and write
                // CLOSED stays behind, also if nothing was reserved yet: a reserve that arrives later is refused.
                Integer held = reservations.put(reservation, CLOSED);
                released = held == null ? 0 : held;
                if (released > 0) {
                    stock.merge(id, released, Integer::sum);
                }
            }
            respond(exchange, 200, "{\"productId\":" + id + ",\"released\":" + released + "}");
            return;
        }
        if (!stock.containsKey(id)) {
            respond(exchange, 404, "{\"status\":404}");
            return;
        }
        int available;
        synchronized (stock) { // check + decrement as one step: concurrent reserves (incident 008 guard) lost updates
            if (reservations.containsKey(reservation)) { // order-service never repeats a reserve: released before it
                available = -1;
            } else {
                available = stock.get(id);
                if (available >= qty) {
                    stock.put(id, available - qty);
                    reservations.put(reservation, qty);
                }
            }
        }
        if (available < 0) {
            respond(exchange, 410, "{\"status\":410,\"code\":\"RESERVATION_CLOSED\"}");
            return;
        }
        if (available < qty) {
            respond(exchange, 409, "{\"status\":409,\"code\":\"OUT_OF_STOCK\"}");
            return;
        }
        sleep(reserveAnswerDelayMillis);
        respond(exchange, 200, "{\"productId\":" + id + ",\"quantity\":" + qty + ",\"unitPrice\":" + prices.get(id)
                + ",\"remaining\":" + (available - qty) + "}");
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
