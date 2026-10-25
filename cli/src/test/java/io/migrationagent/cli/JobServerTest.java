package io.migrationagent.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class JobServerTest {

    private static final String TOKEN = "test-token-0123456789abcdef0123456789abcdef";
    private static final String REPO = "https://github.com/spring-projects/spring-petclinic.git";
    private static final String SHA = "276880edef4c3d1029865d19d6d28e982b9d4d01";

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private JobServer server;
    private MigrationJobs jobs;

    @TempDir
    Path runsRoot;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
        if (jobs != null) {
            jobs.shutdownNow();
        }
    }

    @Test
    void healthNeedsNoToken() throws Exception {
        start(1, (id, repo, commit) -> new MigrationJobs.Result(true, runsRoot));

        HttpResponse<String> response = send(get("/health").build());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json.readTree(response.body()).path("status").asText()).isEqualTo("ok");
    }

    @Test
    void rejectsMissingAndWrongTokens() throws Exception {
        start(1, (id, repo, commit) -> new MigrationJobs.Result(true, runsRoot));

        HttpResponse<String> missing = send(HttpRequest.newBuilder(uri("/jobs"))
                .POST(HttpRequest.BodyPublishers.ofString(body(REPO, SHA))).build());
        HttpResponse<String> wrong = send(HttpRequest.newBuilder(uri("/jobs"))
                .header("Authorization", "Bearer " + TOKEN + "x")
                .POST(HttpRequest.BodyPublishers.ofString(body(REPO, SHA))).build());

        assertThat(missing.statusCode()).isEqualTo(401);
        assertThat(wrong.statusCode()).isEqualTo(401);
    }

    @Test
    void rejectsAnythingButAGithubHttpsRepoUrl() throws Exception {
        start(1, (id, repo, commit) -> new MigrationJobs.Result(true, runsRoot));

        for (String repoUrl : new String[]{
                "file:///etc/passwd",
                "http://github.com/a/b",
                "https://evil.example.com/a/b",
                "https://github.com.evil.example.com/a/b",
                "https://github.com/a/b/../../../internal",
                "https://github.com/onlyowner"}) {
            assertThat(send(postJob(body(repoUrl, SHA))).statusCode())
                    .as(repoUrl).isEqualTo(400);
        }
    }

    @Test
    void rejectsAbbreviatedCommitsAndMalformedBodies() throws Exception {
        start(1, (id, repo, commit) -> new MigrationJobs.Result(true, runsRoot));

        assertThat(send(postJob(body(REPO, "276880e"))).statusCode()).isEqualTo(400);
        assertThat(send(postJob("not json")).statusCode()).isEqualTo(400);
        assertThat(send(postJob("x".repeat(5000))).statusCode()).isEqualTo(413);
    }

    @Test
    void submittedJobRunsToCompletionAndExposesReportAndTrace() throws Exception {
        start(1, (id, repo, commit) -> {
            Path runDir = Files.createDirectories(runsRoot.resolve(id));
            Files.writeString(runDir.resolve("migrate-report.json"), "{\"marker\":\"real-report\"}");
            Files.writeString(runDir.resolve("trace.jsonl"), "{\"type\":\"run_summary\"}\n");
            return new MigrationJobs.Result(true, runDir);
        });

        HttpResponse<String> submitted = send(postJob(body(REPO, SHA)));
        assertThat(submitted.statusCode()).isEqualTo(202);
        String jobId = json.readTree(submitted.body()).path("jobId").asText();
        assertThat(submitted.headers().firstValue("Location")).contains("/jobs/" + jobId);

        JsonNode done = pollUntilFinished(jobId);
        assertThat(done.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(done.path("resolved").asBoolean()).isTrue();
        assertThat(done.path("report").path("marker").asText()).isEqualTo("real-report");

        HttpResponse<String> trace = send(authed(get("/jobs/" + jobId + "/trace")).build());
        assertThat(trace.statusCode()).isEqualTo(200);
        assertThat(trace.body()).contains("run_summary");
    }

    @Test
    void failedJobExposesARedactedErrorInsteadOfALeakedKey() throws Exception {
        start(1, (id, repo, commit) -> {
            throw new IOException("provider rejected gsk_abcdefghijklmnopqrstuvwxyz123456");
        });

        String jobId = json.readTree(send(postJob(body(REPO, SHA))).body()).path("jobId").asText();
        JsonNode done = pollUntilFinished(jobId);

        assertThat(done.path("status").asText()).isEqualTo("FAILED");
        assertThat(done.path("error").asText()).contains("[REDACTED]").doesNotContain("gsk_");
    }

    @Test
    void fullQueueReturns429InsteadOfBlocking() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstStarted = new CountDownLatch(1);
        start(1, (id, repo, commit) -> {
            firstStarted.countDown();
            release.await();
            return new MigrationJobs.Result(false, runsRoot);
        });

        assertThat(send(postJob(body(REPO, SHA))).statusCode()).isEqualTo(202);
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(send(postJob(body(REPO, SHA))).statusCode()).isEqualTo(202);
        assertThat(send(postJob(body(REPO, SHA))).statusCode()).isEqualTo(429);
        release.countDown();
    }

    @Test
    void unknownJobsAndPathsAre404() throws Exception {
        start(1, (id, repo, commit) -> new MigrationJobs.Result(true, runsRoot));

        assertThat(send(authed(get("/jobs/doesnotexist")).build()).statusCode()).isEqualTo(404);
        assertThat(send(authed(get("/jobsfoo")).build()).statusCode()).isEqualTo(404);
    }

    private void start(int maxQueued, MigrationJobs.Runner runner) throws IOException {
        jobs = new MigrationJobs(maxQueued, runner);
        server = new JobServer(0, TOKEN, jobs);
        server.start();
    }

    private JsonNode pollUntilFinished(String jobId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            JsonNode view = json.readTree(send(authed(get("/jobs/" + jobId)).build()).body());
            String status = view.path("status").asText();
            if (status.equals("COMPLETED") || status.equals("FAILED")) {
                return view;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("job " + jobId + " never finished");
    }

    private HttpRequest postJob(String body) {
        return authed(HttpRequest.newBuilder(uri("/jobs")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(uri(path)).GET();
    }

    private HttpRequest.Builder authed(HttpRequest.Builder builder) {
        return builder.header("Authorization", "Bearer " + TOKEN);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + server.port() + path);
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String body(String repoUrl, String commit) {
        return "{\"repoUrl\":\"" + repoUrl + "\",\"commit\":\"" + commit + "\"}";
    }
}
