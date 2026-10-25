package io.migrationagent.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * HTTP front door for {@link MigrationJobs}. Migrations take 10-20+
 * minutes, far past any API gateway's request timeout, so the API is
 * asynchronous: {@code POST /jobs} returns a job id immediately, and
 * {@code GET /jobs/{id}} is polled for status and, once done, the full
 * migrate report.
 *
 * <p>Every route except {@code GET /health} requires
 * {@code Authorization: Bearer <token>}. Inputs are restricted to
 * {@code https://github.com/owner/repo} URLs and full 40-char commit SHAs:
 * the repo URL is handed straight to a git clone running on the server, so
 * accepting {@code file://} or arbitrary hosts would let a caller read
 * local files or probe internal hosts.
 */
final class JobServer {

    static final Pattern GITHUB_REPO_URL =
            Pattern.compile("^https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+?(\\.git)?$");
    static final Pattern FULL_COMMIT_SHA = Pattern.compile("^[0-9a-f]{40}$");
    private static final int MAX_BODY_BYTES = 4096;

    private final HttpServer server;
    private final ExecutorService httpThreads = Executors.newFixedThreadPool(4);
    private final byte[] apiToken;
    private final MigrationJobs jobs;
    private final ObjectMapper json = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    JobServer(int port, String apiToken, MigrationJobs jobs) throws IOException {
        this.apiToken = apiToken.getBytes(StandardCharsets.UTF_8);
        this.jobs = jobs;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/health", this::handleHealth);
        server.createContext("/jobs", this::handleJobs);
        server.setExecutor(httpThreads);
    }

    void start() {
        server.start();
    }

    void stop() {
        server.stop(0);
        httpThreads.shutdownNow();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendError(exchange, 405, "Method not allowed");
                return;
            }
            sendJson(exchange, 200, json.createObjectNode().put("status", "ok"));
        }
    }

    private void handleJobs(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!authorized(exchange)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                sendError(exchange, 401, "Missing or invalid bearer token");
                return;
            }
            String[] segments = exchange.getRequestURI().getPath().replaceAll("/+$", "").split("/");
            // "/jobs" -> ["", "jobs"]; "/jobs/{id}" -> [.., id]; "/jobs/{id}/trace" -> [.., id, "trace"]
            String method = exchange.getRequestMethod();
            if (segments.length < 2 || !"jobs".equals(segments[1])) {
                // HttpServer contexts are plain prefix matches, so "/jobsfoo" also lands here.
                sendError(exchange, 404, "Not found");
            } else if (segments.length == 2 && "POST".equals(method)) {
                submit(exchange);
            } else if (segments.length == 3 && "GET".equals(method)) {
                status(exchange, segments[2]);
            } else if (segments.length == 4 && "trace".equals(segments[3]) && "GET".equals(method)) {
                trace(exchange, segments[2]);
            } else {
                sendError(exchange, 404, "Not found");
            }
        }
    }

    private boolean authorized(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        byte[] presented = header.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(presented, apiToken);
    }

    private void submit(HttpExchange exchange) throws IOException {
        JsonNode body;
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                sendError(exchange, 413, "Request body too large");
                return;
            }
            body = json.readTree(bytes);
        } catch (IOException malformed) {
            sendError(exchange, 400, "Request body must be JSON");
            return;
        }
        String repoUrl = body == null ? null : body.path("repoUrl").asText(null);
        String commit = body == null ? null : body.path("commit").asText(null);
        if (repoUrl == null || !GITHUB_REPO_URL.matcher(repoUrl).matches()) {
            sendError(exchange, 400, "repoUrl must be https://github.com/<owner>/<repo>");
            return;
        }
        if (commit == null || !FULL_COMMIT_SHA.matcher(commit).matches()) {
            sendError(exchange, 400, "commit must be a full 40-character lowercase hex SHA");
            return;
        }
        try {
            MigrationJobs.Job job = jobs.submit(repoUrl, commit);
            exchange.getResponseHeaders().set("Location", "/jobs/" + job.id());
            sendJson(exchange, 202, view(job));
        } catch (MigrationJobs.QueueFullException full) {
            sendError(exchange, 429, full.getMessage());
        }
    }

    private void status(HttpExchange exchange, String jobId) throws IOException {
        Optional<MigrationJobs.Job> job = jobs.get(jobId);
        if (job.isEmpty()) {
            sendError(exchange, 404, "No such job");
            return;
        }
        sendJson(exchange, 200, view(job.get()));
    }

    private void trace(HttpExchange exchange, String jobId) throws IOException {
        Optional<Path> traceFile = jobs.get(jobId)
                .map(MigrationJobs.Job::runDir)
                .map(runDir -> runDir.resolve("trace.jsonl"))
                .filter(Files::exists);
        if (traceFile.isEmpty()) {
            sendError(exchange, 404, "No trace for this job (not finished, or the agent loop never ran)");
            return;
        }
        send(exchange, 200, "application/x-ndjson", Files.readAllBytes(traceFile.get()));
    }

    private ObjectNode view(MigrationJobs.Job job) throws IOException {
        ObjectNode view = json.createObjectNode();
        view.put("jobId", job.id());
        view.put("status", job.status().name());
        view.put("repoUrl", job.repoUrl());
        view.put("commit", job.commit());
        view.set("submittedAt", json.valueToTree(job.submittedAt()));
        view.set("startedAt", json.valueToTree(job.startedAt()));
        view.set("finishedAt", json.valueToTree(job.finishedAt()));
        if (job.resolved() != null) {
            view.put("resolved", job.resolved());
        }
        if (job.error() != null) {
            view.put("error", job.error());
        }
        if (job.runDir() != null) {
            Path report = job.runDir().resolve("migrate-report.json");
            if (Files.exists(report)) {
                view.set("report", json.readTree(report.toFile()));
            }
        }
        return view;
    }

    private void sendError(HttpExchange exchange, int status, String message) throws IOException {
        sendJson(exchange, status, json.createObjectNode().put("error", message));
    }

    private void sendJson(HttpExchange exchange, int status, JsonNode body) throws IOException {
        send(exchange, status, "application/json", json.writeValueAsBytes(body));
    }

    private void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
