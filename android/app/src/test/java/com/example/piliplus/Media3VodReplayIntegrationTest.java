package com.example.piliplus;
import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId;
import androidx.media3.exoplayer.source.SampleQueue;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DummyTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ForwardingTrackOutput;
import androidx.media3.extractor.IndexSeekMap;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.wav.WavExtractor;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.Unit;
import org.junit.Test;

/** Exercises the app's Media3 dependencies and a loopback HTTP server on the host JVM. */
public final class Media3VodReplayIntegrationTest {
    private static final int PAGE = 16 * 1024;
    private static final int TOTAL = 6 * PAGE;
    private static final long HEAP = 192L * 1024 * 1024;
    private static final String TAG = "\"clip-v1\"";

    private enum Mode {
        STRONG, IGNORED_RANGE, CHANGED, NO_TAG, WEAK_TAG, FAIL_TAIL, UNVERIFIED_TAIL, BAD_RANGE, TRUNCATED_TAIL
    }

    private record Request(String path, String range, String ifRange, int status) {}

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Server implements AutoCloseable {
        final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
        final ServerSocket server = new ServerSocket();
        final Thread worker;
        volatile boolean newEntity;
        volatile int firstResponseCutoff;
        volatile int shortenedTotal;
        volatile boolean omitEtag;
        volatile boolean redirectEof;
        volatile boolean malformedEofRange;
        volatile CountDownLatch releaseFirstResponse;
        volatile Throwable serverFailure;

        Server(Mode mode) throws IOException {
            this(mode, null);
        }

        Server(Mode mode, byte[] content) throws IOException {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            worker = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(5_000);
                        respond(client, mode, content);
                    } catch (IOException | AssertionError failure) {
                        if (!server.isClosed()) serverFailure = failure;
                        return;
                    }
                }
            }, "Media3 replay HTTP test server");
            worker.setDaemon(true);
            worker.start();
        }

        private void respond(Socket client, Mode mode, byte[] content) throws IOException {
            var input = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = input.readLine();
            if (requestLine == null) return;
            String path = requestLine.split(" ")[1];
            String range = null;
            String ifRange = null;
            for (String header; (header = input.readLine()) != null && !header.isEmpty();) {
                int separator = header.indexOf(':');
                String name = header.substring(0, separator);
                String value = header.substring(separator + 1).trim();
                if (name.equalsIgnoreCase("Range")) range = value;
                if (name.equalsIgnoreCase("If-Range")) {
                    require(ifRange == null, "wire request sent duplicate If-Range headers");
                    ifRange = value;
                }
            }

            int total = content == null ? TOTAL : content.length;
            boolean reopened = requests.stream().anyMatch(request -> request.path().equals(path));
            boolean retryAfterTruncation = mode == Mode.TRUNCATED_TAIL && requests.size() >= 2;
            boolean change = newEntity || reopened && (mode == Mode.CHANGED || mode == Mode.NO_TAG || mode == Mode.WEAK_TAG);
            boolean ignoreRange = newEntity && ifRange != null || mode == Mode.IGNORED_RANGE || mode == Mode.CHANGED && change ||
                mode == Mode.UNVERIFIED_TAIL && ifRange != null;
            int start = range == null || ignoreRange ? 0 : Integer.parseInt(range.substring(6, range.indexOf('-')));
            boolean unavailable = mode == Mode.FAIL_TAIL && ifRange != null;
            int resourceSize = shortenedTotal == 0 ? total : shortenedTotal;
            if (redirectEof && start == total && !path.equals("/redirected.mp4")) {
                requests.add(new Request(path, range, ifRange, 302));
                client.getOutputStream().write(("HTTP/1.1 302 Found\r\nLocation: /redirected.mp4\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                return;
            }
            boolean unsatisfied = start >= resourceSize;
            int status = unavailable ? 503 : unsatisfied ? 416 : start == 0 ? 200 : 206;
            requests.add(new Request(path, range, ifRange, status));
            String statusLine = switch (status) {
                case 503 -> "503 Service Unavailable";
                case 416 -> "416 Range Not Satisfiable";
                case 206 -> "206 Partial Content";
                default -> "200 OK";
            };
            var headers = new StringBuilder("HTTP/1.1 ").append(statusLine).append("\r\nConnection: close\r\n");
            int length = unavailable || unsatisfied ? 0 : total - start;
            headers.append("Content-Length: ").append(length).append("\r\n");
            if (!omitEtag && mode != Mode.NO_TAG && !(mode == Mode.UNVERIFIED_TAIL && ifRange != null) && !retryAfterTruncation) {
                String tag = mode != Mode.WEAK_TAG && (newEntity || mode == Mode.CHANGED && change)
                    ? "\"clip-v2\"" : TAG;
                headers.append("ETag: ").append(mode == Mode.WEAK_TAG ? "W/" + tag : tag).append("\r\n");
            }
            if (unsatisfied) {
                headers.append(malformedEofRange ? "Content-Range: bytes 0-1/" : "Content-Range: bytes */")
                    .append(resourceSize).append("\r\n");
            } else if (start > 0) {
                int reportedStart = mode == Mode.BAD_RANGE && ifRange != null ? start - 1 : start;
                headers.append("Content-Range: bytes ").append(reportedStart).append('-').append(total - 1)
                    .append('/').append(total).append("\r\n");
            }
            var output = client.getOutputStream();
            output.write(headers.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
            if (unavailable || mode == Mode.TRUNCATED_TAIL && ifRange != null) return;
            byte[] payload = content;
            if (payload == null) {
                payload = new byte[total];
                Arrays.fill(payload, (byte) (change ? 9 : 7));
            }
            try {
                if (!reopened && firstResponseCutoff > 0) {
                    output.write(payload, start, firstResponseCutoff);
                    var release = releaseFirstResponse;
                    if (release != null) {
                        try {
                            require(release.await(5, TimeUnit.SECONDS), "test did not release timed-out response");
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            throw new IOException(error);
                        }
                    }
                } else {
                    output.write(payload, start, length);
                }
            } catch (SocketException ignored) {
                // Some seeks close a response after reading only its prefix or headers.
            }
        }

        DataSpec conditional(String path, long start, String name, String tag) {
            return spec(path, start).withAdditionalHeaders(java.util.Map.of(name, tag));
        }
        DataSpec spec(String path, long start) {
            Uri uri = Uri.parse("http://127.0.0.1:" + server.getLocalPort() + path);
            return new DataSpec.Builder().setUri(uri).setPosition(start)
                .setFlags(DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN | DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .setHttpRequestHeaders(java.util.Map.of("Icy-MetaData", "1")).build();
        }

        @Override
        public void close() throws IOException {
            server.close();
            try {
                worker.join(5_000);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException(error);
            }
            require(!worker.isAlive(), "HTTP fixture server did not stop");
            if (serverFailure != null) throw new AssertionError("HTTP fixture failed", serverFailure);
        }
    }

    private static DataSource source(Media3VodReplayResource resource) {
        return source(resource, 8_000);
    }

    private static DataSource source(Media3VodReplayResource resource, int timeoutMs) {
        var http = new DefaultHttpDataSource.Factory().setReadTimeoutMs(timeoutMs);
        var upstream = new Media3ResumingDataSource(http, () -> 0L, count -> Unit.INSTANCE,
            epoch -> { throw new AssertionError("Unexpected network handover"); }, () -> Long.MAX_VALUE);
        return new Media3VodReplayDataSource(upstream, resource);
    }

    private static void read(DataSource source, int bytes, int value) throws IOException {
        byte[] output = new byte[PAGE];
        int total = 0;
        while (total < bytes) {
            int count = source.read(output, 0, Math.min(output.length, bytes - total));
            require(count > 0, "premature EOF at " + total);
            for (int i = 0; i < count; i++) require(output[i] == value, "mixed entity at " + (total + i));
            total += count;
        }
    }

    private static void prefix(DataSource source, DataSpec spec) throws IOException {
        try {
            require(source.open(spec) == TOTAL - spec.position, "unexpected HTTP open length");
            read(source, 2 * PAGE, 7);
        } finally {
            source.close();
        }
    }

    private static void http(Mode mode) throws IOException {
        try (var server = new Server(mode)) {
            var changed = new AtomicInteger();
            var buffer = new Media3VodReplayBuffer(4 * PAGE, 1);
            var resource = new Media3VodReplayResource(buffer, () -> { changed.incrementAndGet(); return Unit.INSTANCE; });
            var source = source(resource);
            prefix(source, server.spec("/clip", PAGE));
            var requested = server.spec("/clip", PAGE);
            if (mode == Mode.CHANGED) {
                try {
                    source.open(requested);
                    throw new AssertionError("changed entity accepted");
                } catch (IOException expected) {
                    require(changed.get() == 1, "source restart was not requested");
                    require(buffer.snapshot().getReadBytes() == 0, "stale prefix was delivered");
                } finally {
                    source.close();
                }
                buffer.close();
                var replacement = source(new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> Unit.INSTANCE));
                try {
                    replacement.open(requested);
                    read(replacement, TOTAL - PAGE, 9);
                } finally {
                    replacement.close();
                }
                require(server.requests.size() == 3, "source restart failed to send a normal request");
            } else {
                try {
                    require(source.open(requested) == TOTAL - PAGE, "unexpected replay open length");
                    require(server.requests.size() >= 2, "cache bytes unlocked before validation");
                    read(source, TOTAL - PAGE, mode == Mode.NO_TAG || mode == Mode.WEAK_TAG ? 9 : 7);
                    require(source.read(new byte[1], 0, 1) == C.RESULT_END_OF_INPUT, "tail did not end");
                } finally {
                    source.close();
                }
                long expectedHits = mode == Mode.STRONG || mode == Mode.IGNORED_RANGE ? 2 * PAGE : 0;
                require(buffer.snapshot().getReadBytes() == expectedHits, "unexpected HTTP cache hits");
                var second = server.requests.get(1);
                boolean fallback = mode == Mode.FAIL_TAIL || mode == Mode.UNVERIFIED_TAIL || mode == Mode.BAD_RANGE;
                if (expectedHits > 0 || fallback) {
                    require(second.ifRange().equals(TAG) && second.range().equals("bytes=" + 3 * PAGE + "-"),
                        "continuation must use the cached end and a strong If-Range");
                } else {
                    require(second.ifRange() == null && second.range().equals("bytes=" + PAGE + "-"),
                        "unverifiable response must start at the original request position");
                }
                require(server.requests.size() == (fallback ? 3 : 2), "unexpected request count");
                if (fallback) {
                    var retry = server.requests.get(2);
                    require(retry.ifRange() == null && retry.range().equals("bytes=" + PAGE + "-"),
                        "fallback must reopen the original range");
                }

                // A subsequent open can still issue a request outside the cache (also after HTTP 200).
                try {
                    source.open(server.spec("/clip", 0));
                    read(source, 1, mode == Mode.NO_TAG || mode == Mode.WEAK_TAG ? 9 : 7);
                } finally {
                    source.close();
                }
                require(changed.get() == 0, "benign fallback triggered a source restart");
            }
            System.out.printf("%s %s, replay=%d B, rebuild=%d%n", mode, server.requests,
                buffer.snapshot().getReadBytes(), changed.get());
        }
    }

    @Test
    public void matchingIfRangeCanOpenAtExactEof() throws IOException {
        try (var server = new Server(Mode.STRONG)) {
            var resource = new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> {
                throw new AssertionError("exact EOF forced a source rebuild");
            });
            var source = source(resource);
            prefix(source, server.spec("/clip.mp4", 0));
            try {
                source.open(server.conditional("/clip.mp4", 0, "If-Range", TAG));
                read(source, PAGE, 7);
            } finally {
                source.close();
            }
            require(resource.getRetryIdentity() != null, "cached prefix did not set retry identity");
            try {
                require(source.open(server.conditional("/clip.mp4", TOTAL, "If-Range", TAG)) == 0, "expected zero-length open");
                require(source.read(new byte[1], 0, 1) == C.RESULT_END_OF_INPUT, "expected clean EOF");
                require(server.requests.getLast().status() == 416, "fixture did not return 416");
                require(resource.getRetryIdentity() == null, "EOF did not retire cached prefix identity");
            } finally {
                source.close();
            }
            readAgainWithoutValidator(server, source, 7);
            System.out.printf("conditional EOF: %s%n", server.requests);
        }
    }

    @Test
    public void directInterruptedReadCanReachExactEofWithoutKeepingItsRetryIdentity() throws IOException {
        for (Mode mode : List.of(Mode.STRONG, Mode.WEAK_TAG, Mode.NO_TAG)) {
            try (var server = new Server(mode, new byte[TOTAL])) {
                server.firstResponseCutoff = PAGE;
                var resource = new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> {
                    throw new AssertionError("direct retry at exact EOF forced a source rebuild");
                });
                var source = source(resource);
                try {
                    source.open(server.spec("/clip.mp4", 0));
                    read(source, PAGE, 0);
                    try {
                        source.read(new byte[1], 0, 1);
                        throw new AssertionError("fixture did not truncate");
                    } catch (IOException expected) {
                        require(resource.getInterruptedRead() != null, "missing interrupted read state");
                    }
                } finally {
                    source.close();
                }
                try {
                    require(source.open(server.spec("/clip.mp4", TOTAL)) == 0, "direct EOF open was not zero");
                    require(server.requests.getLast().status() == 416, "direct EOF request did not receive 416");
                    require(source.read(new byte[1], 0, 1) == C.RESULT_END_OF_INPUT, "direct EOF failed");
                    require(resource.getInterruptedRead() == null, "direct EOF kept interrupted state");
                } finally {
                    source.close();
                }
                readAgainWithoutValidator(server, source, 0);
                System.out.printf("direct EOF %s: %s%n", mode, server.requests);
            }
        }
    }

    private static void readAgainWithoutValidator(Server server, DataSource source, int value) throws IOException {
        server.omitEtag = true;
        try {
            source.open(server.spec("/clip.mp4", PAGE));
            read(source, PAGE, value);
        } finally {
            source.close();
        }
    }

    @Test
    public void changedLengthValidatorOrRedirectDoesNotQualifyAsExactEof() throws IOException {
        for (String conflict : List.of("shorter", "etag", "redirect", "malformed", "beyond")) {
            try (var server = new Server(Mode.STRONG)) {
                var rebuilds = new AtomicInteger();
                var resource = new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> {
                    rebuilds.incrementAndGet();
                    return Unit.INSTANCE;
                });
                var source = source(resource);
                prefix(source, server.spec("/clip.mp4", 0));
                long requestedEnd = TOTAL;
                switch (conflict) {
                    case "shorter" -> requestedEnd = server.shortenedTotal = TOTAL - 1;
                    case "etag" -> server.newEntity = true;
                    case "redirect" -> server.redirectEof = true;
                    case "malformed" -> server.malformedEofRange = true;
                    case "beyond" -> requestedEnd++;
                }
                try {
                    source.open(server.spec("/clip.mp4", requestedEnd));
                    throw new AssertionError("accepted conflicting EOF " + conflict);
                } catch (IOException expected) {
                    require(server.requests.getLast().status() == 416, "fixture did not exercise 416 for " + conflict);
                    require(rebuilds.get() == (conflict.equals("beyond") ? 0 : 1), "unexpected rebuild for " + conflict);
                    System.out.printf("rejected EOF %s: %s%n", conflict, server.requests);
                } finally {
                    source.close();
                }
            }
        }
    }
    @Test
    public void matchingConditionCannotContinueAnUnverifiedResponseAfterEof() throws IOException {
        try (var server = new Server(Mode.UNVERIFIED_TAIL)) {
            var buffer = new Media3VodReplayBuffer(2 * PAGE, 1);
            var changed = new AtomicInteger();
            var resource = new Media3VodReplayResource(buffer, () -> { changed.incrementAndGet(); return Unit.INSTANCE; });
            var source = source(resource);
            try {
                source.open(server.spec("/clip.mp4", 0));
                read(source, TOTAL, 7);
            } finally {
                source.close();
            }
            try {
                source.open(server.conditional("/clip.mp4", PAGE, "If-Range", TAG));
                throw new AssertionError("matching If-Range accepted an unverified HTTP response");
            } catch (IOException expected) {
                require(changed.get() == 1 && buffer.snapshot().getReadBytes() == 0,
                    "unverified response should request a clean load without emitting bytes");
            } finally {
                source.close();
            }
        }
    }
    private static void conditionalExtractorSeeks() throws IOException {
        try (var server = new Server(Mode.STRONG)) {
            var buffer = new Media3VodReplayBuffer(4 * PAGE, 1);
            var changed = new AtomicInteger();
            var resource = new Media3VodReplayResource(buffer, () -> { changed.incrementAndGet(); return Unit.INSTANCE; });
            var source = source(resource);
            String path = "/clip.mp4";
            // A conditional request can be the first request the adapter sees.
            prefix(source, server.conditional(path, PAGE, "If-Range", TAG));
            require(buffer.snapshot().getStagingBytes() == 2 * PAGE, "conditional initial response was not cached");
            try {
                source.open(server.conditional(path, PAGE, "if-range", TAG));
                read(source, 3 * PAGE, 7);
            } finally {
                source.close();
            }
            require(buffer.snapshot().getReadBytes() == 2 * PAGE, "conditional cached prefix missed");
            require(server.requests.get(1).range().equals("bytes=" + 3 * PAGE + "-"), "did not resume at the cached end");
            // ExtractingLoadable closes/reopens before EOF on RESULT_SEEK, using the previous ETag.
            try {
                source.open(server.conditional(path, 3 * PAGE, "IF-RANGE", TAG));
                read(source, PAGE + 1, 7);
            } finally {
                source.close();
            }
            require(buffer.snapshot().getReadBytes() == 3 * PAGE, "verified HTTP bytes were not written back");
            require(server.requests.get(2).range().equals("bytes=" + 4 * PAGE + "-"), "repeated jump did not resume from new cached end");
            require(changed.get() == 0, "matching If-Range incorrectly forced source recreation");

            var nonmatching = server.conditional(path, PAGE, "if-range", "\"other\"");
            try {
                source.open(nonmatching);
                read(source, 1, 7);
            } finally {
                source.close();
            }
            require(server.requests.get(3).range().equals("bytes=" + PAGE + "-") &&
                server.requests.get(3).ifRange().equals("\"other\""), "mismatching If-Range entered replay");
            require(buffer.snapshot().getReadBytes() == 3 * PAGE, "mismatching condition read cached bytes");

            var ambiguous = server.conditional(path, PAGE, "if-range", TAG)
                .withAdditionalHeaders(java.util.Map.of("If-Range", "\"other\""));
            try {
                source.open(ambiguous);
                read(source, 1, 7);
            } finally {
                source.close();
            }
            require(server.requests.get(4).range().equals("bytes=" + PAGE + "-"), "ambiguous condition entered replay");
            server.newEntity = true;
            try {
                source.open(server.conditional(path, 3 * PAGE, "If-Range", TAG));
                throw new AssertionError("conditional seek opened a changed entity");
            } catch (IOException expected) {
                require(changed.get() == 1 && buffer.snapshot().getReadBytes() == 3 * PAGE,
                    "entity change failed to isolate a new load");
            } finally {
                source.close();
            }
            var replacement = source(new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> Unit.INSTANCE));
            try {
                replacement.open(server.spec(path, 3 * PAGE));
                read(replacement, 3 * PAGE, 9);
            } finally {
                replacement.close();
            }
            System.out.printf("conditional extractor jumps: hits=%d B, clean rebuild=%d, %s%n",
                buffer.snapshot().getReadBytes(), changed.get(), server.requests);
        }
    }
    private static void directReadRetry(Mode mode, boolean timeout, boolean entityChanged) throws IOException {
        try (var server = new Server(mode)) {
            server.firstResponseCutoff = PAGE;
            if (timeout) server.releaseFirstResponse = new CountDownLatch(1);
            var buffer = new Media3VodReplayBuffer(4 * PAGE, 1);
            var rebuilds = new AtomicInteger();
            var resource = new Media3VodReplayResource(buffer, () -> { rebuilds.incrementAndGet(); return Unit.INSTANCE; });
            var source = source(resource, 600);
            try {
                source.open(server.spec("/clip.mp4", 0));
                read(source, PAGE, 7);
                try {
                    source.read(new byte[1], 0, 1);
                    throw new AssertionError("truncated direct HTTP response treated as EOF");
                } catch (IOException error) {
                    if (timeout) require(error.getCause() instanceof SocketTimeoutException, "expected a real socket timeout");
                    require(rebuilds.get() == 0, "rebuild must wait for retry verification");
                }
            } finally {
                if (server.releaseFirstResponse != null) server.releaseFirstResponse.countDown();
                source.close();
            }

            server.newEntity = entityChanged;
            DataSpec retry = server.spec("/clip.mp4", PAGE);
            boolean verified = mode == Mode.STRONG && !entityChanged;
            try {
                source.open(retry);
                if (verified) {
                    read(source, TOTAL - PAGE, 7);
                    require(source.read(new byte[1], 0, 1) == C.RESULT_END_OF_INPUT, "verified retry did not end");
                } else {
                    source.read(new byte[1], 0, 1);
                    throw new AssertionError("direct retry delivered an unverified suffix");
                }
            } catch (IOException error) {
                if (verified) throw error;
                require(rebuilds.get() == 1, "unverified direct retry did not rebuild once");
            } finally {
                source.close();
            }
            require(server.requests.get(1).status() == 206 && server.requests.get(1).range().equals("bytes=" + PAGE + "-"),
                "test did not issue the real progressive retry at the interrupted offset");
            require(buffer.snapshot().getReadBytes() == 0, "test exercised cache rather than direct network reads");
            if (!verified) {
                try {
                    source.open(retry);
                    throw new AssertionError("invalid extractor kept retrying");
                } catch (IOException expected) {
                    require(rebuilds.get() == 1 && server.requests.size() == 2, "retired load issued another retry");
                } finally {
                    source.close();
                }
                var replacement = source(new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> Unit.INSTANCE));
                try {
                    replacement.open(retry);
                    read(replacement, TOTAL - PAGE, entityChanged ? 9 : 7);
                } finally {
                    replacement.close();
                }
            }
            System.out.printf("direct %s %s (changed=%s): rebuilds=%d, replay=0, %s%n",
                mode, timeout ? "timeout" : "truncation", entityChanged, rebuilds.get(), server.requests);
        }
    }

    @Test
    public void timedOutDirectNetworkReadRequiresVerifiedEntityOnRetry() throws IOException {
        directReadRetry(Mode.STRONG, true, false);
        directReadRetry(Mode.STRONG, true, true);
        directReadRetry(Mode.NO_TAG, true, true);
        directReadRetry(Mode.WEAK_TAG, true, true);
    }

    @Test
    public void prematureDirectEofFollowsTheSameRuleAsNetworkTimeout() throws IOException {
        directReadRetry(Mode.STRONG, false, false);
        directReadRetry(Mode.NO_TAG, false, true);
    }

    @Test
    public void weaklyTaggedCacheOnlyReadCanCloseNormallyAndRelocateBeforeEof() throws IOException {
        try (var server = new Server(Mode.WEAK_TAG, new byte[TOTAL])) {
            var buffer = new Media3VodReplayBuffer(3 * PAGE, 1);
            var resource = new Media3VodReplayResource(buffer, () -> { throw new AssertionError("ordinary reposition requested a rebuild"); });
            var source = source(resource);
            try {
                source.open(server.spec("/clip.mp4", 3 * PAGE));
                read(source, 3 * PAGE, 0);
                require(source.read(new byte[1], 0, 1) == C.RESULT_END_OF_INPUT, "normal EOF failed");
            } finally {
                source.close();
            }
            try {
                source.open(server.spec("/clip.mp4", 3 * PAGE));
                read(source, PAGE, 0);
                require(buffer.snapshot().getReadBytes() == PAGE && server.requests.size() == 1,
                    "weakly tagged complete tail did not replay");
            } finally {
                source.close();
            }
            // An internal RESULT_SEEK closes normally and can reposition outside the cached suffix.
            try {
                source.open(server.spec("/clip.mp4", PAGE));
                read(source, PAGE, 0);
                require(server.requests.size() == 2 && server.requests.get(1).ifRange() == null,
                    "internal relocation with weak ETag did not issue a normal request");
            } finally {
                source.close();
            }
        }
    }
    private static void retryAfterTruncation() throws IOException {
        try (var server = new Server(Mode.TRUNCATED_TAIL)) {
            var buffer = new Media3VodReplayBuffer(4 * PAGE, 1);
            var changed = new AtomicInteger();
            var resource = new Media3VodReplayResource(buffer, () -> { changed.incrementAndGet(); return Unit.INSTANCE; });
            var source = source(resource);
            var spec = server.spec("/clip", PAGE);
            prefix(source, spec);
            try {
                source.open(spec);
                read(source, 2 * PAGE, 7);
                source.read(new byte[1], 0, 1);
                throw new AssertionError("truncated tail passed as complete");
            } catch (IOException expected) {
                require(buffer.snapshot().getReadBytes() == 2 * PAGE, "did not deliver the cached prefix first");
            } finally {
                source.close();
            }
            try {
                source.open(server.spec("/clip", 3 * PAGE));
                throw new AssertionError("unverified retry could be spliced into the cached prefix");
            } catch (IOException expected) {
                require(changed.get() == 1 && server.requests.size() == 3, "unverified retry did not request a clean load");
            } finally {
                source.close();
            }
            var replacement = source(new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> Unit.INSTANCE));
            try {
                replacement.open(server.spec("/clip", 3 * PAGE));
                read(replacement, 3 * PAGE, 7);
            } finally {
                replacement.close();
            }
            System.out.printf("TRUNCATED_TAIL %s, clean restart=%d%n", server.requests, changed.get());
        }
    }
    private static void historyAndEofReplay(Mode mode) throws IOException {
        try (var server = new Server(mode)) {
            var buffer = new Media3VodReplayBuffer(8 * PAGE, 2);
            var videoResource = new Media3VodReplayResource(buffer, () -> Unit.INSTANCE);
            var audioResource = new Media3VodReplayResource(buffer, () -> Unit.INSTANCE);
            videoResource.updateSeekMap(new IndexSeekMap(new long[] {0, 2 * PAGE, 4 * PAGE},
                new long[] {0, 2_000_000, 4_000_000}, 6_000_000));
            audioResource.updateSeekMap(new IndexSeekMap(new long[] {0, PAGE, 2 * PAGE, 3 * PAGE, 4 * PAGE},
                new long[] {0, 1_000_000, 2_000_000, 3_000_000, 4_000_000}, 6_000_000));
            var audio = source(audioResource);
            var video = source(videoResource);
            // Four cached pages per track. The separate audio has its complete suffix from 2*PAGE.
            var audioSpec = server.spec("/audio", 2 * PAGE);
            var videoSpec = server.spec("/video", 0);
            try {
                audio.open(audioSpec);
                read(audio, 4 * PAGE, 7);
            } finally {
                audio.close();
            }
            try {
                video.open(videoSpec);
                read(video, 2 * PAGE, 7);
                buffer.updatePlaybackPosition(1_750_000);
                read(video, 2 * PAGE, 7); // Still before the next keyframe.
                require(buffer.snapshot().getHistoryBytes() == 0, "mid-GOP bytes counted as history");
                buffer.updatePlaybackPosition(4_250_000);
                read(video, 2 * PAGE, 7); // Promotion happens before new prefetch can evict it.
                buffer.updatePlaybackPosition(0); // Backward seek after playback advanced.
            } finally {
                video.close();
            }
            int requests = server.requests.size();
            try {
                video.open(videoSpec);
                read(video, TOTAL, 7);
            } finally {
                video.close();
            }
            try {
                audio.open(audioSpec);
                read(audio, 4 * PAGE, 7);
            } finally {
                audio.close();
            }
            var hits = buffer.snapshot();
            require(server.requests.size() == requests, "complete suffix should never reopen HTTP");
            require(hits.getHistoryReadBytes() == 6L * PAGE, "backward seek missed promoted audio/video bytes");
            require(hits.getStagingReadBytes() == 4L * PAGE, "staging hits are not separately counted");
            require(hits.getHistoryBytes() + hits.getStagingBytes() + hits.getPooledBytes() <= 2 * buffer.getBudgetBytes(),
                "payload pools exceeded their session budget");
            System.out.printf("EOF %s: history=%d B, staging=%d B, no additional HTTP requests%n",
                mode, hits.getHistoryReadBytes(), hits.getStagingReadBytes());
        }
    }

    @Test
    public void freshExtractorSeekCanResetAWeaklyTaggedInterruptedLoad() throws IOException {
        try (var server = new Server(Mode.WEAK_TAG, silenceWav())) {
            server.firstResponseCutoff = PAGE;
            var resource = new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> {
                throw new AssertionError("fresh seek tried to rebuild the source");
            });
            var source = source(resource);
            var extractor = resource.extractor(WavExtractor.FACTORY);
            var output = new ExtractorOutput() {
                @Override
                public TrackOutput track(int id, int type) { return new DummyTrackOutput(); }
                @Override
                public void endTracks() {}
                @Override
                public void seekMap(SeekMap map) {}
            };
            try {
                var request = server.spec("/silence.wav", 0);
                long length = source.open(request);
                extractor.init(source, source.getUri(), source.getResponseHeaders(), 0, length, output);
                extractor.seek(0, 0);
                var position = new PositionHolder();
                try {
                    while (extractor.read(position) == Extractor.RESULT_CONTINUE) {}
                    throw new AssertionError("short unverified WAV response did not fail");
                } catch (IOException expected) {
                    require(resource.getInterruptedRead() != null, "partial direct read did not record its failure");
                }
                source.close();

                // ProgressiveMediaPeriod initializes its input, then calls seek before the next read.
                long audioOffset = 44 + 16_000;
                length = source.open(server.spec("/silence.wav", audioOffset));
                extractor.init(source, source.getUri(), source.getResponseHeaders(), audioOffset, audioOffset + length, output);
                extractor.seek(audioOffset, 500_000);
                require(extractor.read(position) == Extractor.RESULT_CONTINUE, "fresh seek did not advance the actual extractor");
            } finally {
                source.close();
                extractor.release();
            }
        }
    }

    @Test
    public void interruptedLoaderDoesNotArmANetworkRetryForItsReplacement() throws IOException {
        try (var server = new Server(Mode.WEAK_TAG, new byte[TOTAL])) {
            server.firstResponseCutoff = PAGE;
            var resource = new Media3VodReplayResource(new Media3VodReplayBuffer(4 * PAGE, 1), () -> {
                throw new AssertionError("interrupted loader triggered source recreation");
            });
            var source = source(resource);
            try {
                source.open(server.spec("/clip.mp4", 0));
                read(source, PAGE, 0);
                Thread.currentThread().interrupt();
                try {
                    source.read(new byte[1], 0, 1);
                    throw new AssertionError("interrupted read did not fail");
                } catch (IOException expected) {
                    require(resource.getInterruptedRead() == null, "canceled read was classified as a retry");
                } finally {
                    Thread.interrupted();
                }
            } finally {
                source.close();
            }
            try {
                source.open(server.spec("/clip.mp4", PAGE));
                read(source, PAGE, 0);
            } finally {
                source.close();
            }
        }
    }
    private static byte[] silenceWav() {
        int audioBytes = 12 * PAGE;
        return ByteBuffer.allocate(44 + audioBytes).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x46464952).putInt(36 + audioBytes).putInt(0x45564157).putInt(0x20746d66)
            .putInt(16).putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000)
            .putShort((short) 2).putShort((short) 16).putInt(0x61746164).putInt(audioBytes).array();
    }

    private static final class ExtractedTrack implements AutoCloseable, ExtractorOutput {
        private final Server server;
        private final String path;
        private final Extractor extractor;
        private final Media3VodReplayResource resource;
        private final DataSource source;
        private final PositionHolder reposition = new PositionHolder();
        private DefaultExtractorInput input;
        private SeekMap map;
        private long timestampUs = -1;
        private long lastKeyframeUs = -1;
        private final TrackOutput output = new ForwardingTrackOutput(new DummyTrackOutput()) {
            @Override
            public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData crypto) {
                timestampUs = timeUs;
                if ((flags & C.BUFFER_FLAG_KEY_FRAME) != 0) lastKeyframeUs = timeUs;
            }
        };

        ExtractedTrack(Server server, String path, Extractor extractor, Media3VodReplayBuffer buffer) {
            this.server = server;
            this.path = path;
            this.extractor = extractor;
            resource = new Media3VodReplayResource(buffer, () -> { throw new AssertionError("fixture entity changed"); });
            source = source(resource);
            extractor.init(this);
        }

        @Override
        public TrackOutput track(int id, int type) { return output; }

        @Override
        public void endTracks() {}

        @Override
        public void seekMap(SeekMap seekMap) {
            map = seekMap;
            resource.updateSeekMap(seekMap);
        }

        private void open(DataSpec spec) throws IOException {
            long length = source.open(spec);
            input = new DefaultExtractorInput(source, spec.position, spec.position + length);
        }

        void start() throws IOException { open(server.spec(path, 0)); }

        void readThrough(long targetUs) throws IOException {
            while (timestampUs < targetUs) {
                int result = extractor.read(input, reposition);
                require(result != Extractor.RESULT_END_OF_INPUT, "fixture ended before " + targetUs);
                if (result == Extractor.RESULT_SEEK) {
                    source.close();
                    open(server.conditional(path, reposition.position, "If-Range", TAG));
                }
            }
        }

        long rewind(long targetUs) throws IOException {
            var point = map.getSeekPoints(targetUs).first;
            source.close();
            open(server.spec(path, point.position));
            extractor.seek(point.position, targetUs);
            timestampUs = -1;
            readThrough(point.timeUs);
            return point.position;
        }

        @Override
        public void close() throws IOException {
            try {
                source.close();
            } finally {
                extractor.release();
            }
        }
    }

    private static void standaloneAudio() throws IOException {
        var buffer = new Media3VodReplayBuffer(4 * PAGE, 1);
        try (var server = new Server(Mode.STRONG, silenceWav());
             var audio = new ExtractedTrack(server, "/silence.wav", new WavExtractor(), buffer)) {
            audio.start();
            for (long tick = 0; tick <= 1_500_000; tick += 250_000) {
                audio.readThrough(tick);
                buffer.updatePlaybackPosition(tick);
            }
            buffer.updatePlaybackPosition(500_000);
            long seekByte = audio.rewind(500_000);
            require(buffer.snapshot().getHistoryReadBytes() > 0, "WAV extractor backseek missed played history");
            require(server.requests.get(1).ifRange().equals(TAG), "audio tail was not verified");
            System.out.printf("standalone WAV: backseek to byte %d, history=%d B, requests=%s%n", seekByte,
                buffer.snapshot().getHistoryReadBytes(), server.requests);
        }
    }

    @Test
    public void separateMp4AndWavBackseekAcrossKeyframesReadsHistoryForBoth() throws IOException {
        byte[] fixture;
        try (var file = getClass().getResourceAsStream("/media3/vod-keyframes.mp4")) {
            require(file != null, "missing generated MP4 fixture");
            fixture = file.readAllBytes();
        }
        var buffer = new Media3VodReplayBuffer(16 * PAGE, 2);
        try (var videoServer = new Server(Mode.STRONG, fixture);
             var audioServer = new Server(Mode.STRONG, silenceWav());
             var video = new ExtractedTrack(videoServer, "/video.mp4", new Mp4Extractor(), buffer);
             var audio = new ExtractedTrack(audioServer, "/audio.wav", new WavExtractor(), buffer)) {
            video.start();
            audio.start();
            for (long tick = 0; tick <= 3_250_000; tick += 250_000) {
                // Read ahead on both actual extractors, advancing by the production tick interval.
                video.readThrough(tick + 250_000);
                audio.readThrough(tick + 250_000);
                buffer.updatePlaybackPosition(tick);
            }
            require(video.lastKeyframeUs == 3_000_000, "video did not run past three keyframes");
            buffer.updatePlaybackPosition(1_250_000);
            video.rewind(1_250_000);
            require(video.lastKeyframeUs == 1_000_000, "video did not rewind across keyframes");
            long videoHit = buffer.snapshot().getHistoryReadBytes();
            require(videoHit > 0, "MP4 keyframe was not read from history");
            audio.rewind(1_250_000);
            long audioHit = buffer.snapshot().getHistoryReadBytes() - videoHit;
            require(audioHit > 0, "split audio history could not be reused");
            System.out.printf("MP4+WAV from 3.25s to 1.25s: video history=%d B, audio history=%d B, video=%s, audio=%s%n",
                videoHit, audioHit, videoServer.requests, audioServer.requests);
        }
    }
    private static LoadControl.Parameters params(Timeline timeline, long buffered) {
        return params(timeline, 0, buffered);
    }

    private static LoadControl.Parameters params(Timeline timeline, long position, long buffered) {
        return new LoadControl.Parameters(PlayerId.UNSET, timeline, new MediaPeriodId(timeline.getUidOfPeriod(0)),
            position, buffered, 1, true, true, C.TIME_UNSET, C.TIME_UNSET);
    }

    private static void sample(SampleQueue queue, long time, int size) {
        queue.sampleData(new ParsableByteArray(new byte[size]), size, 0);
        queue.sampleMetadata(time, C.BUFFER_FLAG_KEY_FRAME, size, 0, null);
    }

    private static void loading(boolean live, String uri, int tracks) {
        int block = C.DEFAULT_BUFFER_SEGMENT_SIZE;
        var timeline = new SinglePeriodTimeline(60_000_000L, true, false, false, null,
            new MediaItem.Builder().setUri(Uri.parse(uri)).build());
        var policy = Media3BufferPolicyKt.resolveMedia3BufferPolicy(block, 16_000, live, HEAP);
        var control = new Media3LoadControl(policy);
        control.onPrepared(PlayerId.UNSET);
        var empty = params(timeline, 0);
        var allocator = control.getAllocator(PlayerId.UNSET);
        var queues = new SampleQueue[tracks];
        var groups = new TrackGroup[tracks];
        for (int index = 0; index < tracks; index++) {
            var format = new Format.Builder().setSampleMimeType(index == 0 ? "video/avc" : "audio/mp4a-latm").build();
            groups[index] = new TrackGroup("track " + index, format);
            queues[index] = SampleQueue.createWithoutDrm(allocator);
            queues[index].format(format);
        }
        control.onTracksSelected(empty, new TrackGroupArray(groups), new ExoTrackSelection[tracks]);
        for (var queue : queues) {
            sample(queue, 0, block / 2);
            sample(queue, 33_333, block / 2 - 1);
            queue.discardToEnd();
        }
        boolean vod = !live && uri.startsWith("http");
        require(allocator.getTotalBytesAllocated() == tracks * block, "test did not reproduce retained queue tails");
        boolean expectedLoading = !live;
        require(control.shouldContinueLoading(params(timeline, 33_333)) == expectedLoading,
            "forward target did not account for exactly one retained block per track (or changed live/local)");
        require(control.shouldContinueLoading(empty) == expectedLoading, "unexpected empty-queue loading decision");
        if (vod) {
            sample(queues[0], 66_666, 4 * block);
            require(!control.shouldContinueLoading(params(timeline, 500_000)), "normal target must still limit prefetch");
            require(control.shouldContinueLoading(empty), "ahead video starves the lagging track");
            sample(queues[0], 99_999, policy.getMaxVodLoadHeadroomBytes());
            require(!control.shouldContinueLoading(empty), "empty-playback headroom must remain bounded");
        }
        System.out.printf("loading %s (live=%s) %d queues: retained %d B, VOD headroom checked=%s%n",
            uri, live, tracks, tracks * block, vod);
    }

    private static void consume(SampleQueue queue, long... timestamps) {
        var holder = new FormatHolder();
        var input = new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL);
        require(queue.read(holder, input, 0, false) == C.RESULT_FORMAT_READ, "queue did not return format");
        for (long timestamp : timestamps) {
            input.clear();
            require(queue.read(holder, input, 0, false) == C.RESULT_BUFFER_READ && input.timeUs == timestamp,
                "queue did not deliver consumed sample " + timestamp);
        }
        require(queue.read(holder, input, 0, false) == C.RESULT_NOTHING_READ, "queue should have no unread samples");
    }

    private static void loadingAfterConsumption(int tracks) {
        int block = C.DEFAULT_BUFFER_SEGMENT_SIZE;
        var timeline = new SinglePeriodTimeline(60_000_000L, true, false, false, null,
            MediaItem.fromUri(Uri.parse("https://example.invalid/clip.mp4")));
        var policy = Media3BufferPolicyKt.resolveMedia3BufferPolicy(block, 16_000, false, HEAP);
        var control = new Media3LoadControl(policy);
        control.onPrepared(PlayerId.UNSET);
        var allocator = control.getAllocator(PlayerId.UNSET);
        var video = SampleQueue.createWithoutDrm(allocator);
        var videoFormat = new Format.Builder().setSampleMimeType("video/avc").build();
        video.format(videoFormat);
        sample(video, 0, 3 * block + 1);
        sample(video, 33_333, 6 * block + 1);
        consume(video, 0, 33_333);
        var audioFormat = new Format.Builder().setSampleMimeType("audio/mp4a-latm").build();
        var audio = SampleQueue.createWithoutDrm(allocator);
        audio.format(audioFormat);
        if (tracks == 2) {
            sample(video, 80_000, 2 * block);
            require(video.isReady(false), "video should still have an unconsumed sample");
            sample(audio, 0, block + 1);
            sample(audio, 10_000, block + 1);
            consume(audio, 0, 10_000);
            require(!audio.isReady(false), "audio must stall the shared playback clock");
        }
        TrackGroup[] groups = tracks == 1 ? new TrackGroup[] {new TrackGroup("video", videoFormat)} :
            new TrackGroup[] {new TrackGroup("video", videoFormat), new TrackGroup("audio", audioFormat)};
        control.onTracksSelected(params(timeline, 0), new TrackGroupArray(groups), new ExoTrackSelection[tracks]);
        long bufferedEnd = tracks == 1 ? video.getLargestQueuedTimestampUs() :
            Math.min(video.getLargestQueuedTimestampUs(), audio.getLargestQueuedTimestampUs());
        long clock = bufferedEnd - 1_000;
        video.discardTo(clock, false, true);
        audio.discardTo(clock, false, tracks == 2);
        int bytesWhileClockIsStalled = allocator.getTotalBytesAllocated();
        require(bytesWhileClockIsStalled > (tracks + 1) * block, "did not reproduce retained multi-block samples");
        boolean atOneMs = control.shouldContinueLoading(params(timeline, clock, bufferedEnd - clock));
        video.discardTo(bufferedEnd, false, true);
        audio.discardTo(bufferedEnd, false, tracks == 2);
        int atEnd = allocator.getTotalBytesAllocated();
        boolean atZero = control.shouldContinueLoading(params(timeline, bufferedEnd, 0));
        System.out.printf("consume/discardTo %d track(s): 1ms=%s at %d B, 0ms=%s at %d B%n",
            tracks, atOneMs, bytesWhileClockIsStalled, atZero, atEnd);
        require(atOneMs && atZero, "small-budget VOD would stall before the playback clock can move");
        for (int tick = 0; tick < 3; tick++) {
            require(control.shouldContinueLoading(params(timeline, clock, 1_000)),
                "fixed playback clock prevented another load decision");
        }
        require(!control.shouldContinueLoading(params(timeline, clock, 500_000)), "normal prefetch exceeded the target");
        sample(video, 66_666, policy.getMaxVodLoadHeadroomBytes());
        require(!control.shouldContinueLoading(params(timeline, clock, 1_000)), "starvation headroom exceeded its bound");
    }
    @Test
    public void httpReplayAndFallback() throws IOException {
        for (var mode : Mode.values()) {
            if (mode != Mode.TRUNCATED_TAIL) http(mode);
        }
    }

    @Test
    public void truncatedTailCannotResumeWithoutAVerifiedEntity() throws IOException {
        retryAfterTruncation();
    }

    @Test
    public void matchingIfRangeSurvivesExtractorReopens() throws IOException {
        conditionalExtractorSeeks();
    }

    @Test
    public void splitAudioAndVideoReplayHistoryBeforeTheirOwnSeekPoints() throws IOException {
        historyAndEofReplay(Mode.STRONG);
        historyAndEofReplay(Mode.NO_TAG);
        historyAndEofReplay(Mode.WEAK_TAG);
    }

    @Test
    public void audioWavExtractorBackseekReplaysPlayedBytes() throws IOException {
        standaloneAudio();
    }

    @Test
    public void drainedQueuesRetainOneBlockWithoutChangingLiveOrLocalLoading() {
        loading(false, "http://example.invalid/clip.mp4", 1);
        loading(false, "http://example.invalid/clip.mp4", 2);
        loading(false, "file:///clip.mp4", 2);
        loading(true, "http://example.invalid/clip.mp4", 2);
    }

    @Test
    public void consumedLargeKeyframesCannotStallSingleTrackLowWaterLoading() {
        loadingAfterConsumption(1);
    }

    @Test
    public void laggingAudioCannotStallSplitTrackLowWaterLoading() {
        loadingAfterConsumption(2);
    }
}
