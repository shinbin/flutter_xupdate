package com.xuexiang.flutter_xupdate;

import android.os.SystemClock;

import com.xuexiang.xupdate.logs.UpdateLog;

import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** One download. Partial bytes are private to its bounded retry loop. */
final class ResumableApkDownload {
    interface Progress {
        void update(float fraction, long total);
    }

    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    private static final int MAX_RETRIES = 3;
    private static final long RANGE_BYTES = 1024 * 1024;
    private static final String LOG_TAG = "XUpdateDownload";

    private final OkHttpClient client;
    private final Request request;
    private final File target;
    private final Progress progress;
    private Call current;
    private boolean cancelled;
    private String validator;
    private long total = -1;

    ResumableApkDownload(OkHttpClient client, String url, File target, Progress progress) {
        this.client = client;
        this.request = new Request.Builder().url(url).header("Accept-Encoding", "identity").build();
        this.target = target;
        this.progress = progress;
    }

    synchronized void cancel() {
        cancelled = true;
        if (current != null) current.cancel();
        notifyAll();
    }

    private void checkCancelled() throws IOException {
        if (cancelled) throw new IOException("Download cancelled");
    }

    private synchronized Call startCall(Request next) throws IOException {
        checkCancelled();
        current = client.newCall(next);
        return current;
    }

    private synchronized void awaitRetry(long delayMs) throws IOException {
        checkCancelled();
        try {
            wait(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Retry interrupted", e);
        }
        checkCancelled();
    }

    File execute() throws IOException {
        File dir = target.getAbsoluteFile().getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Cannot create APK directory");
        }
        File partial = File.createTempFile("xupdate-", ".part", dir);
        try {
            int consecutiveFailures = 0;
            for (int attempt = 1; ; attempt++) {
                long offset = validator == null ? 0 : partial.length();
                if (total >= 0 && offset >= total) offset = 0;
                long lastByte = -1;
                Request.Builder next = request.newBuilder();
                if (offset > 0) {
                    long remaining = (total >= 0 ? total : Long.MAX_VALUE) - offset;
                    lastByte = offset + Math.min(RANGE_BYTES, remaining) - 1;
                    next.header("Range", "bytes=" + offset + "-" + lastByte).header("If-Range", validator);
                }
                long started = SystemClock.elapsedRealtime();
                try {
                    transfer(startCall(next.build()), partial, offset, lastByte);
                    if (total < 0 || partial.length() == total) break;
                    // A complete range is progress. The next range has its own retry budget.
                    consecutiveFailures = 0;
                } catch (NetworkFailure e) {
                    String trace = "id=" + partial.getName() + " attempt=" + attempt + " offset=" + offset;
                    UpdateLog.dTag(LOG_TAG, trace + " transferFailed error=" + e.cause.getClass().getSimpleName()
                            + " savedBytes=" + partial.length() + " totalBytes=" + total
                            + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
                    if (consecutiveFailures == MAX_RETRIES) throw e.cause;
                    long delay = 1000L << consecutiveFailures;
                    consecutiveFailures++;
                    UpdateLog.dTag(LOG_TAG, trace + " retryDelayMs=" + delay);
                    awaitRetry(delay);
                }
            }
            synchronized (this) {
                checkCancelled();
                if (!partial.renameTo(target)) throw new IOException("Cannot publish downloaded APK");
            }
            UpdateLog.dTag(LOG_TAG, "id=" + partial.getName() + " complete");
            return target;
        } catch (IOException e) {
            UpdateLog.dTag(LOG_TAG, "id=" + partial.getName() + " stopped error=" + e.getClass().getSimpleName()
                    + " savedBytes=" + partial.length());
            throw e;
        } finally {
            if (partial.exists()) partial.delete();
        }
    }

    private void transfer(Call call, File partial, long offset, long lastByte) throws IOException {
        Response response;
        try {
            response = call.execute();
        } catch (IOException e) {
            throw new NetworkFailure(e);
        }
        try (Response ignored = response) {
            ResponseBody body = response.body();
            long expectedEnd;
            if (response.code() == 200 && body != null) {
                offset = 0;
                total = body.contentLength();
                expectedEnd = total;
                validator = response.header("ETag");
                if (validator == null || validator.startsWith("W/")) {
                    validator = response.header("Last-Modified");
                }
            } else if (response.code() == 206 && body != null && offset > 0) {
                String range = response.header("Content-Range", "");
                String returnedValidator = response.header(validator.startsWith("\"") ? "ETag" : "Last-Modified");
                if (returnedValidator != null && !returnedValidator.equals(validator)) {
                    throw new IOException("APK changed during ranged download");
                }
                expectedEnd = validateRange(range, offset, lastByte, body.contentLength());
            } else {
                IOException error = new IOException("APK download HTTP " + response.code());
                if (response.code() == 408 || response.code() == 502 ||
                        response.code() == 503 || response.code() == 504) throw new NetworkFailure(error);
                throw error;
            }
            InputStream in = body.byteStream();
            try (FileOutputStream out = new FileOutputStream(partial, offset > 0)) {
                byte[] buffer = new byte[32 * 1024];
                long written = offset;
                int lastPercent = -1;
                while (true) {
                    int count;
                    try {
                        count = in.read(buffer);
                    } catch (IOException e) {
                        throw new NetworkFailure(e);
                    }
                    if (count == -1) break;
                    if (expectedEnd >= 0 && count > expectedEnd - written) {
                        throw new IOException("APK response exceeds declared range");
                    }
                    out.write(buffer, 0, count);
                    written += count;
                    if (total > 0) {
                        float fraction = (float) ((double) written / total);
                        int percent = (int) (fraction * 100);
                        if (percent != lastPercent) progress.update(fraction, total);
                        lastPercent = percent;
                    }
                }
                if (written == 0) throw new IOException("Empty APK response");
                if (expectedEnd >= 0 && written != expectedEnd) {
                    throw new NetworkFailure(new EOFException("Incomplete APK response"));
                }
            }
        }
    }

    /** Returns the exclusive end of this response, which may precede the end of the APK. */
    private long validateRange(String range, long offset, long lastByte, long length) throws IOException {
        Matcher match = RANGE.matcher(range);
        if (!match.matches()) throw new IOException("Unexpected Content-Range: " + range);
        try {
            long start = Long.parseLong(match.group(1));
            long end = Long.parseLong(match.group(2));
            long size = Long.parseLong(match.group(3));
            if (start != offset || end < start || end > lastByte || end >= size ||
                    (total >= 0 && size != total) || (length >= 0 && length != end - start + 1)) {
                throw new IOException("Unexpected Content-Range: " + range);
            }
            total = size;
            return end + 1;
        } catch (NumberFormatException e) {
            throw new IOException("Unexpected Content-Range: " + range, e);
        }
    }

    /** Only transport errors are retryable. File and protocol errors propagate directly. */
    private static final class NetworkFailure extends IOException {
        final IOException cause;

        NetworkFailure(IOException cause) {
            super(cause);
            this.cause = cause;
        }
    }
}
