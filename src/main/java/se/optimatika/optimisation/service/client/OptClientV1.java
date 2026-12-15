package se.optimatika.optimisation.service.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * HTTP client wrapper for the Optimisation Service REST API (version {@code v1}).
 * <p>
 * The service uses an asynchronous queue-based protocol:
 * <ol>
 * <li>{@link #putOnQueue(byte[], String, boolean) putOnQueue} — submit a serialised model and receive a queue
 * key</li>
 * <li>{@link #pollResult(String) pollResult} — poll with that key until the status changes from
 * {@code "PENDING"} to {@code "DONE"}</li>
 * </ol>
 * Both methods return raw JSON. The {@code *Parsed} variants ({@link #putOnQueueParsed},
 * {@link #pollResultParsed}) additionally parse the JSON into a {@code Map} and convert the result string to
 * an {@link OptResult}.
 * <p>
 * Where the service supports it, a solve is followed over one open connection rather than polled for:
 * {@link #putOnQueue(byte[], String, boolean) putOnQueue} keeps the connection open and the service sends
 * each change of status as it happens, so {@link #pollResult(String) pollResult} answers from what has
 * already arrived without asking the service again. A connection that is cut, or goes 45 s without an event –
 * the service repeats the status every 15 s – is reopened by the next {@link #pollResult(String) pollResult}.
 * Against a service that does not stream, each call is one request, as before. Either way the methods return
 * the same JSON, so callers need not know which it is.
 * <p>
 * Connecting times out after 30 s. The requests the service answers at once – {@link #abort(String) abort},
 * {@link #pollResult(String) pollResult} and the environment – time out after 60 s, with an
 * {@link HttpTimeoutException}. {@link #putOnQueue(byte[], String, boolean) putOnQueue} and
 * {@link #translate(byte[], String, String) translate} take as long as the model's size makes them, and have
 * no timeout beyond connecting.
 * <p>
 * A submitted model can be abandoned again before it finishes, with {@link #abort(String)}. The solve then
 * ends up {@code "DONE"} without a result.
 * <p>
 * A client made with a licence key sends it with every request, as {@code Authorization: Bearer <key>}.
 * Optimatika's shared instance goes by it: with a key in force, a solve gets the full solver suite and is
 * billed to the key's subscription. Without one it runs with the limits of no key. A deployment of your own
 * ignores the header – it has its key configured. Send a key only over HTTPS.
 * <p>
 * This class can be used standalone for direct HTTP access, or indirectly through {@link OptModel} which adds
 * model building, serialisation, and result polling on top.
 * <p>
 * The method signatures of {@link #putOnQueue} and {@link #pollResult} are compatible with ojAlgo's
 * {@code Optimisation.ModelSubmitter} and {@code Optimisation.ResultPoller} functional interfaces. Use them
 * as method references with {@code Optimisation.Environment.setRemoteSolver(client::putOnQueue,
 * client::pollResult)} to enable {@code ExpressionsBasedModel.submit} to solve via the service.
 * <p>
 * Thread-safe: the underlying {@link java.net.http.HttpClient} is shared and reused for all requests.
 *
 * @see OptModel
 */
public final class OptClientV1 {

    /**
     * One solve being followed: the latest event its stream delivered, and whether that stream is still open.
     * The service ends the stream once the solve is done, aborted included. {@link #abort(String)} closes it
     * too, whatever the answer: an abort that reached another instance of the service aborts nothing there,
     * and a closed stream is then what tells the instance solving it that nobody follows it any longer.
     */
    private static final class Followed {

        private final InputStream myBody;
        private final BufferedReader myEvents;
        private volatile long myLastEvent = System.nanoTime();
        private volatile String myLatest;
        private volatile boolean myOpen = true;

        Followed(final InputStream body, final BufferedReader events, final String first) {
            super();
            myBody = body;
            myEvents = events;
            myLatest = first;
        }

        /**
         * Closes the connection, and with it ends {@link #read()}. The response body is closed, not the
         * reader: the reading thread holds the reader's lock while it waits for the next event, which can be
         * 15 s away.
         */
        void close() {
            myOpen = false;
            try {
                myBody.close();
            } catch (IOException cause) {
                // Closed either way.
            }
        }

        boolean isOpen() {
            return myOpen;
        }

        String latest() {
            return myLatest;
        }

        /**
         * How long since the latest event arrived, in nanoseconds.
         */
        long nanosSinceLastEvent() {
            return System.nanoTime() - myLastEvent;
        }

        /**
         * Keeps the latest event until the stream ends – with the solve, or because the connection was cut.
         */
        void read() {
            try {
                for (String event = OptClientV1.nextEvent(myEvents); event != null; event = OptClientV1.nextEvent(myEvents)) {
                    myLatest = event;
                    myLastEvent = System.nanoTime();
                }
            } catch (IOException cause) {
                // Cut. Whoever polls next reconnects.
            } finally {
                myOpen = false;
                try {
                    myEvents.close();
                } catch (IOException cause) {
                    // Closed either way.
                }
            }
        }

    }

    /**
     * Map key for the queue identifier ({@link String}). Present in every response from both
     * {@link #putOnQueueParsed} and {@link #pollResultParsed}. Pass this value to {@link #pollResult} or
     * {@link #pollResultParsed} to check progress and retrieve the solution.
     */
    public static final String KEY = "key";
    /**
     * Map key for the notice ({@link String}) the service gives a solve that met a size or time limit: which
     * limit, and what would lift it. Present only when the status is {@code "DONE"} and the solve met a limit.
     */
    public static final String NOTICE = "notice";
    /**
     * Map key for the number of already running solves that {@link #abortAll()} stopped.
     *
     * @deprecated {@link #abortAll()} no longer returns anything: servers no longer offer abort-all. To be
     *             removed in 2.0.
     */
    @Deprecated(since = "1.1.0", forRemoval = true)
    public static final String ONGOING = "ongoing";
    /**
     * Map key for the number of not yet started solves that {@link #abortAll()} took off the queue.
     *
     * @deprecated {@link #abortAll()} no longer returns anything: servers no longer offer abort-all. To be
     *             removed in 2.0.
     */
    @Deprecated(since = "1.1.0", forRemoval = true)
    public static final String QUEUED = "queued";
    /**
     * Map key for the parsed solver result ({@link OptResult}). Present only in maps returned by
     * {@link #pollResultParsed} (or {@link #putOnQueueParsed} if the solver completes immediately) when the
     * status is {@code "DONE"} and the server included a result string.
     */
    public static final String RESULT = "result";

    /**
     * Map key for the solver status ({@link String}). Always present. The value is {@code "PENDING"} while
     * the solver is still working, or {@code "DONE"} when the solution is ready.
     */
    public static final String STATUS = "status";

    private static final String ABORT = "/optimisation/v1/abort/";
    private static final String AUTHORIZATION = "Authorization";
    private static final HttpResponse.BodyHandler<String> BODY_HANDLER = HttpResponse.BodyHandlers.ofString();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30L);
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String EVENT_STREAM = "text/event-stream";
    private static final String FIELD_AVAILABLE = "\"available\"";
    private static final String PATH_ENVIRONMENT = "/optimisation/v1/environment";
    private static final String POLL_RESULT = "/optimisation/v1/poll-result/";
    private static final String PUT_ON_QUEUE = "/optimisation/v1/put-on-queue/";
    /**
     * How long a stream may go without an event before it is taken for cut – a connection that died without
     * being closed. Three of the service's 15 s heartbeats.
     */
    private static final Duration STREAM_IDLE = Duration.ofSeconds(45L);
    /** How long to wait for the answer to a request the service answers at once. */
    private static final Duration TIMEOUT = Duration.ofSeconds(60L);
    private static final String TRANSLATE = "/optimisation/v1/translate/";

    /**
     * Convenience factory that parses the given string as a {@link URI}.
     *
     * @param uri base URI of the optimisation service (scheme + host + port, no path)
     * @see #OptClientV1(URI)
     */
    public static OptClientV1 newInstance(final String uri) {
        return new OptClientV1(URI.create(uri));
    }

    /**
     * Convenience factory that parses the given string as a {@link URI}, for a client that sends a licence
     * key.
     *
     * @param uri        base URI of the optimisation service (scheme + host + port, no path)
     * @param licenceKey the licence key to send with every request, or null for none
     * @see #OptClientV1(URI, String)
     */
    public static OptClientV1 newInstance(final String uri, final String licenceKey) {
        return new OptClientV1(URI.create(uri), licenceKey);
    }

    private static boolean isError(final HttpResponse<?> response) {
        return response.statusCode() < 200 || response.statusCode() >= 300;
    }

    private static boolean isEventStream(final HttpResponse<?> response) {
        return response.headers().firstValue(CONTENT_TYPE).map(type -> type.startsWith(EVENT_STREAM)).orElse(Boolean.FALSE).booleanValue();
    }

    private static boolean isPending(final String json) {
        return json.contains("\"status\":\"PENDING\"");
    }

    /**
     * The failure to report for an answer with an error status: the status, the request it answered, and the
     * start of the body – the service sends none, but something in between may say what went wrong.
     */
    private static IOException newError(final String request, final int status, final String body) {

        String excerpt = body != null ? body.strip() : "";

        if (excerpt.length() > 200) {
            excerpt = excerpt.substring(0, 200) + "…";
        }

        return new IOException("HTTP " + status + " from " + request + (excerpt.isEmpty() ? "" : ": " + excerpt));
    }

    /**
     * The data of the next server-sent event, or null once the stream has ended.
     */
    private static String nextEvent(final BufferedReader events) throws IOException {

        StringBuilder data = null;

        for (String line = events.readLine(); line != null; line = events.readLine()) {

            if (line.isEmpty()) {
                if (data != null) {
                    return data.toString();
                }
            } else if (line.startsWith("data:")) {
                String value = line.startsWith("data: ") ? line.substring(6) : line.substring(5);
                if (data == null) {
                    data = new StringBuilder(value);
                } else {
                    data.append('\n').append(value);
                }
            }
        }

        return null;
    }

    /**
     * Reads back what {@code Optimisation.Result.toString()} wrote – a state, an objective value, and the
     * solution vector between braces.
     */
    private static OptResult parseResult(final String result) {

        int firstSpace = result.indexOf(' ');
        int atMark = result.indexOf(" @ ");

        String state = result.substring(0, firstSpace);
        String valueStr = result.substring(firstSpace + 1, atMark);
        BigDecimal value = "NaN".equals(valueStr) ? BigDecimal.ZERO : new BigDecimal(valueStr);

        String solutionPart = result.substring(result.indexOf('{') + 1, result.lastIndexOf('}')).trim();
        List<BigDecimal> solution;
        if (solutionPart.isEmpty()) {
            solution = List.of();
        } else {
            String[] parts = solutionPart.split(", ");
            solution = new ArrayList<>(parts.length);
            for (String part : parts) {
                solution.add(new BigDecimal(part));
            }
        }

        return new OptResult(state, value, solution);
    }

    private static String readAll(final HttpResponse<InputStream> response) throws IOException {
        try (InputStream body = response.body()) {
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int skipWhitespace(final String json, final int from) {

        int retVal = from;

        while (retVal < json.length() && Character.isWhitespace(json.charAt(retVal))) {
            retVal++;
        }

        return retVal;
    }

    /**
     * How many entries the {@code solvers.available} array of an environment response holds. Counting the
     * quoted entries is enough for that one question, and keeps this client free of a JSON dependency.
     */
    static int parseAvailableSolvers(final String json) {

        if (json == null) {
            return 0;
        }

        for (int at = json.indexOf(FIELD_AVAILABLE); at >= 0; at = json.indexOf(FIELD_AVAILABLE, at + 1)) {

            // The name has to be a field whose value is the array, not the same word occurring inside some
            // other field's text. Anything else and this is the wrong match, so keep looking.
            int colon = OptClientV1.skipWhitespace(json, at + FIELD_AVAILABLE.length());
            if (colon >= json.length() || json.charAt(colon) != ':') {
                continue;
            }

            int pos = OptClientV1.skipWhitespace(json, colon + 1);
            if (pos >= json.length() || json.charAt(pos) != '[') {
                continue;
            }

            int close = json.indexOf(']', pos);
            if (close < 0) {
                return 0;
            }

            int quotes = 0;
            for (int q = json.indexOf('"', pos); q >= 0 && q < close; q = json.indexOf('"', q + 1)) {
                quotes++;
            }

            return quotes / 2;
        }

        return 0;
    }

    /**
     * The fields of a queue response, every value a quoted string – which the three endpoints answering with
     * one only ever send. A {@link #RESULT} is replaced by the {@link OptResult} it describes.
     */
    static Map<String, Object> parseResponse(final String json) {

        Map<String, Object> map = new LinkedHashMap<>();

        int pos = 0;
        while (true) {
            int keyStart = json.indexOf('"', pos);
            if (keyStart < 0) {
                break;
            }
            int keyEnd = json.indexOf('"', keyStart + 1);
            String fieldName = json.substring(keyStart + 1, keyEnd);
            int valStart = json.indexOf('"', keyEnd + 1);
            int valEnd = json.indexOf('"', valStart + 1);
            map.put(fieldName, json.substring(valStart + 1, valEnd));
            pos = valEnd + 1;
        }

        Object result = map.get(RESULT);

        if (result != null) {
            map.put(RESULT, OptClientV1.parseResult(result.toString()));
        }

        return map;
    }

    private final HttpClient myClient;
    /**
     * The solves followed over a stream, by key – from the moment one is submitted or reconnected to until
     * its result has been handed out, or it is aborted.
     */
    private final Map<String, Followed> myFollowed = new ConcurrentHashMap<>();
    private final String myHost;
    /** Sent with every request, or null when there is none. */
    private final String myLicenceKey;
    private final Duration myStreamIdle;
    private final Duration myTimeout;

    /**
     * Without a licence key.
     *
     * @param host base URI of the optimisation service (scheme + host + port, no path), e.g.
     *             {@code URI.create("https://example.com")}
     * @throws IllegalArgumentException if the URI contains a path
     */
    public OptClientV1(final URI host) {
        this(host, null);
    }

    /**
     * @param host       base URI of the optimisation service (scheme + host + port, no path), e.g.
     *                   {@code URI.create("https://example.com")}
     * @param licenceKey the licence key to send with every request, or null (or blank) for none
     * @throws IllegalArgumentException if the URI contains a path
     */
    public OptClientV1(final URI host, final String licenceKey) {
        this(host, licenceKey, TIMEOUT, STREAM_IDLE);
    }

    /**
     * With a timeout and a stream idle limit other than the defaults – for tests, which cannot wait that long.
     */
    OptClientV1(final URI host, final String licenceKey, final Duration timeout, final Duration streamIdle) {

        Objects.requireNonNull(host);

        if (host.getPath().length() > 0) {
            throw new IllegalArgumentException("The URI path must be empty!");
        }

        myHost = host.toASCIIString();
        myLicenceKey = licenceKey != null && !licenceKey.isBlank() ? licenceKey.strip() : null;
        myTimeout = Objects.requireNonNull(timeout);
        myStreamIdle = Objects.requireNonNull(streamIdle);
        myClient = HttpClient.newBuilder().cookieHandler(new CookieManager()).connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * Abandons one queued or ongoing solve. Returns the raw JSON response body, which has the same shape as
     * {@link #pollResult(String)} and reports the solve as {@code "DONE"} without a {@code "result"} – the
     * partial solution the solver had reached is discarded.
     * <p>
     * Only the named solve is affected. Other solves, whether already running or still waiting in the queue,
     * are left alone.
     * <p>
     * Aborting a solve that has already finished is a no-op: it stays {@code "DONE"} and keeps its result.
     * <p>
     * The client stops following the solve as well, and closes its stream, whatever the answer. On a service
     * that runs as several instances the abort may reach one that does not know the solve, and return
     * {@code null}. On a service with a grace period, the closed stream then tells the instance solving it,
     * which aborts it once that has run out – unless something between client and service keeps the stream
     * open, as Cloud Run does. Then the solve runs on until it finishes or reaches its time limit.
     *
     * @param key the queue identifier returned by {@link #putOnQueue}
     * @return the raw JSON response body, or {@code null} if the server does not know this key, which
     *         includes keys whose results have expired
     * @throws IOException          if the HTTP request fails or times out, or the service answers with an
     *                              error status other than 404
     * @throws InterruptedException if the thread is interrupted while waiting for the response
     * @see #abortParsed(String)
     */
    public String abort(final String key) throws IOException, InterruptedException {

        URI uri = URI.create(myHost + ABORT + key);

        HttpRequest request = this.newRequest(uri).timeout(myTimeout).POST(HttpRequest.BodyPublishers.noBody()).build();

        // Closed first, so that it does not wait on the abort's answer. Should the abort reach another instance,
        // or fail, the closed stream is left to tell the right one – which then aborts the solve once its grace
        // period runs out, where nothing between client and server hides the close.
        Followed followed = myFollowed.remove(key);
        if (followed != null) {
            followed.close();
        }

        HttpResponse<String> response = myClient.send(request, BODY_HANDLER);

        if (response.statusCode() == 404) {
            return null;
        }

        if (OptClientV1.isError(response)) {
            throw OptClientV1.newError("abort", response.statusCode(), response.body());
        }

        return response.body();
    }

    /**
     * Always throws: servers no longer offer abort-all. It reached only one of a service's instances, and let
     * one client stop every other client's solves. Abandon each solve with {@link #abort(String)} instead.
     *
     * @return never
     * @throws UnsupportedOperationException always
     * @deprecated Servers no longer offer abort-all. Use {@link #abort(String)} for each solve. To be removed
     *             in 2.0.
     */
    @Deprecated(since = "1.1.0", forRemoval = true)
    public Map<String, Object> abortAll() {
        throw new UnsupportedOperationException("Servers no longer offer abort-all; abandon each solve with abort(String)");
    }

    /**
     * Calls {@link #abort(String)} and parses the JSON response into the same map that
     * {@link #pollResultParsed} returns – {@link #KEY} and {@link #STATUS}, and {@link #RESULT} only if the
     * solve had already finished with one before the abort arrived.
     * <p>
     * Returns an empty map if the server does not know the key, on a network or interruption error, or when
     * the service answers with an error status.
     *
     * @param key the queue identifier returned by {@link #putOnQueue}
     * @return a parsed map of the server response, or an empty map
     * @see #abort(String)
     */
    public Map<String, Object> abortParsed(final String key) {

        try {

            String body = this.abort(key);

            if (body == null) {
                return Map.of();
            }

            return OptClientV1.parseResponse(body);

        } catch (IOException | InterruptedException cause) {

            return Map.of();
        }
    }

    /**
     * Queries the server's {@code /environment} endpoint and returns its description of itself, as raw JSON:
     * the build it was packaged from, the runtime it is on (memory, threads, architecture), what its licence
     * permits, and which solvers it has.
     * <p>
     * The solver list is what that deployment has – it is deliberately not fixed across deployments – each
     * assumed to work until it turns out not to. {@code solvers.verified} is true when the list is what passed
     * the server's solver self-test, which a request with {@code ?verify=true} runs.
     * <p>
     * Returns {@code "?"} if the server is unreachable.
     */
    public String getServiceEnvironment() {

        try {

            HttpRequest request = this.newRequest(URI.create(myHost + PATH_ENVIRONMENT)).timeout(myTimeout).GET().build();

            HttpResponse<String> response = myClient.send(request, BODY_HANDLER);

            return response.body();

        } catch (Exception cause) {
            return "?";
        }
    }

    /**
     * Checks that this API is usable: that the host is reachable, that {@code /optimisation/v1/} is mounted
     * there, and that the deployment has at least one solver to work with.
     * <p>
     * Deliberately not the server's {@code /health} endpoint. That answers whether an operator should restart
     * the container, which is both broader and narrower than what a caller needs to know – broader because a
     * future handler failing has nothing to do with solving, and narrower because a process can be in perfect
     * health while this API is not mounted on it at all.
     * <p>
     * Returns {@code false} on any error or unexpected response.
     */
    public boolean isServiceAvailable() {

        try {

            HttpRequest request = this.newRequest(URI.create(myHost + PATH_ENVIRONMENT)).timeout(myTimeout).GET().build();

            HttpResponse<String> response = myClient.send(request, BODY_HANDLER);

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return false;
            }

            // Not gated on the deployment having finished probing its native solvers – the built-in ones are
            // listed before that finishes, and they solve.
            return OptClientV1.parseAvailableSolvers(response.body()) > 0;

        } catch (Exception cause) {
            return false;
        }
    }

    /**
     * Creates a new {@link OptModel} backed by this client. The model provides a builder API for defining
     * variables, constraints, and an objective, then submitting to the service via
     * {@link OptModel#minimise()} or {@link OptModel#maximise()}.
     */
    public OptModel newModel() {
        return new OptModel(this);
    }

    /**
     * Polls for the result of a previously submitted model. Returns the raw JSON response body.
     * <p>
     * While the solver is still working the response looks like:
     *
     * <pre>
     * {
     *   "key":"PmkvX3SNQ0gjRtCD",
     *   "status":"PENDING"
     * }
     * </pre>
     *
     * When done:
     *
     * <pre>
     * {
     *   "key":"PmkvX3SNQ0gjRtCD",
     *   "status":"DONE",
     *   "result":"OPTIMAL 13.0 @ { 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1 }"
     * }
     * </pre>
     *
     * The {@code "result"} string follows the format produced by {@code Optimisation.Result.toString()} and
     * can be parsed with {@code Optimisation.Result.parse(String)}.
     * <p>
     * While the solve is followed over an open stream this returns the latest status received, without a
     * request. Otherwise it asks the service, and starts following the solve if the service streams.
     * <p>
     * This method's signature is compatible with ojAlgo's {@code Optimisation.ResultPoller} functional
     * interface.
     *
     * @param key the queue identifier returned by {@link #putOnQueue}
     * @return the raw JSON response body
     * @throws IOException          if the HTTP request fails or times out, if the service answers with an
     *                              error status, or if it does not know the key – it has forgotten the solve,
     *                              or the request reached a server instance other than the one solving it.
     *                              Submitting the model again is up to the caller.
     * @throws InterruptedException if the thread is interrupted while waiting for the response
     * @see #pollResultParsed(String)
     */
    public String pollResult(final String key) throws IOException, InterruptedException {

        Followed followed = myFollowed.get(key);

        if (followed != null) {

            // Open first: once the stream has ended, its latest event is final.
            boolean open = followed.isOpen();
            String latest = followed.latest();

            if (!OptClientV1.isPending(latest)) {
                myFollowed.remove(key, followed);
                return latest;
            }

            if (open && followed.nanosSinceLastEvent() < myStreamIdle.toNanos()) {
                return latest;
            }

            // Cut, or silent for longer than the service's heartbeats allow – a connection that died without
            // being closed. Replaced by the reconnect below, if there is one.
            followed.close();
            myFollowed.remove(key, followed);
        }

        String uri = myHost + POLL_RESULT + key;

        HttpRequest request = this.newRequest(URI.create(uri)).header("Accept", EVENT_STREAM).GET().build();

        HttpResponse<InputStream> response = this.sendAwaitingHeaders(request);

        if (response.statusCode() == 404) {
            response.body().close();
            throw new IOException("The service does not know " + key);
        }

        if (OptClientV1.isError(response)) {
            throw OptClientV1.newError("poll-result", response.statusCode(), OptClientV1.readAll(response));
        }

        if (OptClientV1.isEventStream(response)) {
            return this.follow(response);
        }

        return OptClientV1.readAll(response);
    }

    /**
     * Calls {@link #pollResult(String)} and parses the JSON response into a map with the following entries:
     * <ul>
     * <li>{@link #KEY} ({@link String}) — the queue identifier (always present)</li>
     * <li>{@link #STATUS} ({@link String}) — {@code "PENDING"} or {@code "DONE"} (always present)</li>
     * <li>{@link #RESULT} ({@link OptResult}) — the parsed solver result (present only when status is
     * {@code "DONE"} and the server included a result string)</li>
     * </ul>
     * On network or interruption errors, an error status, or a key the service does not know, returns a map
     * with just {@link #KEY} and {@link #STATUS} ({@code "DONE"}) and no {@link #RESULT}.
     *
     * @param key the queue identifier returned by {@link #putOnQueue}
     * @return a parsed map of the server response
     * @see #pollResult(String)
     */
    public Map<String, Object> pollResultParsed(final String key) {

        try {

            String body = this.pollResult(key);

            return OptClientV1.parseResponse(body);

        } catch (IOException | InterruptedException cause) {

            return Map.of(KEY, key, STATUS, "DONE");
        }
    }

    /**
     * Submits a serialised model to the solver queue. Returns the raw JSON response body.
     * <p>
     * A typical response:
     *
     * <pre>
     * {
     *   "key":"PmkvX3SNQ0gjRtCD",
     *   "status":"PENDING"
     * }
     * </pre>
     *
     * The {@code "key"} value is the queue identifier to pass to {@link #pollResult(String)}. The
     * {@code "status"} is normally {@code "PENDING"} but may be {@code "DONE"} if the solver completes
     * immediately (in which case a {@code "result"} field is also present).
     * <p>
     * Returns as soon as the model is queued, whether or not the service streams. If it does, the solve is
     * then followed in the background, for {@link #pollResult(String)} to answer from.
     * <p>
     * This method's signature is compatible with ojAlgo's {@code Optimisation.ModelSubmitter} functional
     * interface.
     *
     * @param data     the serialised model bytes (EBM or MPS format)
     * @param format   the model format: {@code "EBM"} or {@code "MPS"}
     * @param maximize {@code true} to maximise, {@code false} to minimise
     * @return the raw JSON response body
     * @throws IOException          if the HTTP request fails, or the service answers with an error status –
     *                              429 when its queue is full, for example
     * @throws InterruptedException if the thread is interrupted while waiting for the response
     * @see #putOnQueueParsed(byte[], String, boolean)
     */
    public String putOnQueue(final byte[] data, final String format, final boolean maximize) throws IOException, InterruptedException {

        URI uri = URI.create(myHost + PUT_ON_QUEUE + format + "/" + (maximize ? "MAX" : "MIN"));

        // No timeout: the answer takes as long as uploading the model does. Giving up on it after the service
        // had accepted the model would leave a solve running that nothing could name.
        HttpRequest request = this.newRequest(uri).header("Accept", EVENT_STREAM).POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();

        HttpResponse<InputStream> response = myClient.send(request, HttpResponse.BodyHandlers.ofInputStream());

        if (OptClientV1.isError(response)) {
            throw OptClientV1.newError("put-on-queue", response.statusCode(), OptClientV1.readAll(response));
        }

        if (OptClientV1.isEventStream(response)) {
            return this.follow(response);
        }

        return OptClientV1.readAll(response);
    }

    /**
     * Calls {@link #putOnQueue(byte[], String, boolean)} and parses the JSON response into a map with the
     * following entries:
     * <ul>
     * <li>{@link #KEY} ({@link String}) — the queue identifier to pass to {@link #pollResultParsed} (always
     * present)</li>
     * <li>{@link #STATUS} ({@link String}) — {@code "PENDING"} or {@code "DONE"} (always present)</li>
     * <li>{@link #RESULT} ({@link OptResult}) — present only if the solver completed immediately</li>
     * </ul>
     * On network or interruption errors, or an error status, returns a map with just {@link #STATUS}
     * ({@code "DONE"}) and no {@link #KEY} or {@link #RESULT}.
     *
     * @param data     the serialised model bytes (EBM or MPS format)
     * @param format   the model format: {@code "EBM"} or {@code "MPS"}
     * @param maximize {@code true} to maximise, {@code false} to minimise
     * @return a parsed map of the server response
     * @see #putOnQueue(byte[], String, boolean)
     */
    public Map<String, Object> putOnQueueParsed(final byte[] data, final String format, final boolean maximize) {

        try {

            String body = this.putOnQueue(data, format, maximize);

            return OptClientV1.parseResponse(body);

        } catch (IOException | InterruptedException cause) {

            return Map.of(STATUS, "DONE");
        }
    }

    /**
     * Translates a model from one file format to another.
     *
     * @param data         the serialised model bytes in the input format
     * @param inputFormat  the format of the input data: {@code "EBM"}, {@code "LP"}, or {@code "MPS"}
     * @param outputFormat the desired output format: {@code "EBM"}, {@code "LP"}, or {@code "MPS"}
     * @return the model serialised in the output format
     */
    public byte[] translate(final byte[] data, final String inputFormat, final String outputFormat) {

        try {

            URI uri = URI.create(myHost + TRANSLATE + inputFormat.toUpperCase() + "/" + outputFormat.toUpperCase());

            HttpRequest request = this.newRequest(uri).POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();

            HttpResponse<byte[]> response = myClient.send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() != 200) {
                throw new RuntimeException("Translation failed with status " + response.statusCode());
            }

            return response.body();

        } catch (IOException | InterruptedException cause) {
            throw new RuntimeException(cause);
        }
    }

    /**
     * Returns the first event of a stream – the current status – and, unless that already ends the solve,
     * keeps reading the rest in the background.
     */
    private String follow(final HttpResponse<InputStream> response) throws IOException {

        InputStream body = response.body();
        BufferedReader events = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));

        String first;
        try {
            first = OptClientV1.nextEvent(events);
        } catch (IOException cause) {
            events.close();
            throw cause;
        }

        if (first == null) {
            events.close();
            throw new IOException("The stream ended without an event");
        }

        if (!OptClientV1.isPending(first)) {
            events.close();
            return first;
        }

        String key = (String) OptClientV1.parseResponse(first).get(KEY);

        Followed followed = new Followed(body, events, first);

        // Replaces one whose stream was cut, or a second stream for the same solve – which ends by itself
        // with that solve.
        myFollowed.put(key, followed);

        Thread reader = new Thread(followed::read, "optimisation-stream-" + key);
        reader.setDaemon(true);
        reader.start();

        return first;
    }

    /**
     * A request to the URI, carrying the licence key if this client has one.
     */
    private HttpRequest.Builder newRequest(final URI uri) {

        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(uri);

        if (myLicenceKey != null) {
            builder.header(AUTHORIZATION, "Bearer " + myLicenceKey);
        }

        return builder;
    }

    /**
     * Sends a request the service answers at once, waiting at most the timeout for the answer to start. A
     * stream that starts in time then runs for as long as the solve does.
     */
    private HttpResponse<InputStream> sendAwaitingHeaders(final HttpRequest request) throws IOException, InterruptedException {

        // Not the request's own timeout: newer JDKs apply that until the body has been read, which would cut
        // every stream.
        CompletableFuture<HttpResponse<InputStream>> answer = myClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());

        try {
            return answer.get(myTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException cause) {
            answer.cancel(true);
            throw new HttpTimeoutException("No answer in " + myTimeout.toMillis() + " ms");
        } catch (InterruptedException cause) {
            answer.cancel(true);
            throw cause;
        } catch (ExecutionException cause) {
            Throwable failure = cause.getCause();
            if (failure instanceof IOException) {
                throw (IOException) failure;
            }
            throw new IOException(failure);
        }
    }

}
