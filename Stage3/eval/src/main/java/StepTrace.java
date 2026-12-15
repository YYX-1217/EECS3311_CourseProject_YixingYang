import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/** Routes only allowlisted, observed values to the receiver for the current input. */
final class StepTrace implements AutoCloseable {
    private static final String AUTH = "Authorization=Bearer ";
    private final JSONArray events = new JSONArray();
    private final CheckedExporter exporter;
    private final SdkTracerProvider provider;

    StepTrace(JSONObject settings) {
        CheckedExporter target = null;
        if (settings != null) {
            try {
                URI uri = URI.create(settings.getString("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT"));
                String auth = settings.getString("OTEL_EXPORTER_OTLP_TRACES_HEADERS");
                // The unchanged Python runner starts its receiver beside the Java process.
                if (!"http".equals(uri.getScheme()) || uri.getHost() == null
                        || !Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost())
                        || uri.getPort() < 1 || !"/v1/traces".equals(uri.getPath())
                        || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                        || !"http/protobuf".equals(settings.optString("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL"))
                        || !auth.startsWith(AUTH) || auth.length() == AUTH.length()) {
                    throw new IllegalArgumentException();
                }
                target = new CheckedExporter(OtlpHttpSpanExporter.builder()
                        .setEndpoint(uri.toString()).addHeader("Authorization", auth.substring("Authorization=".length()))
                        .setTimeout(Duration.ofSeconds(3)).build());
            } catch (RuntimeException failure) {
                System.err.println("Trace settings unavailable; returning the actual answer.");
            }
        }
        exporter = target;
        provider = target == null ? null : SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(target)).build();
    }

    <T> T tool(String name, JSONObject arguments, Supplier<T> call, Function<T, Object> observedResult) {
        Span span = span("execute_tool " + name);
        span.setAttribute("gen_ai.operation.name", "execute_tool");
        span.setAttribute("gen_ai.tool.name", name);
        span.setAttribute("gen_ai.tool.call.arguments", arguments.toString());
        var event = new JSONObject().put("kind", "tool").put("name", name).put("arguments", arguments);
        try {
            T value = call.get();
            Object result = observedResult.apply(value);
            event.put("result", result);
            span.setAttribute("gen_ai.tool.call.result", result.toString());
            span.setStatus(StatusCode.OK);
            return value;
        } catch (RuntimeException failure) {
            event.put("status", "failed");
            span.setStatus(StatusCode.ERROR);
            throw failure;
        } finally {
            events.put(event);
            span.end();
        }
    }

    void state(boolean before, boolean after, boolean retry) {
        var event = new JSONObject().put("kind", "session").put("saved_before", before)
                .put("saved_after", after).put("replayed_request", retry);
        events.put(event);
        Span span = span("session state");
        span.setAttribute("eecs.vehicle.saved_before", before);
        span.setAttribute("eecs.vehicle.saved_after", after);
        span.setAttribute("eecs.request.replayed", retry);
        span.end();
    }

    JSONArray events() { return events; }

    void planDecision(String action, String outcome) {
        events.put(new JSONObject().put("kind", "plan_decision").put("action", action).put("outcome", outcome));
    }

    private Span span(String name) {
        if (provider == null) return Span.getInvalid();
        return provider.get("eecs3311.stage3").spanBuilder(name).startSpan();
    }

    boolean delivered() {
        if (provider == null || exporter.results.isEmpty()) return false;
        return provider.forceFlush().join(4, TimeUnit.SECONDS).isSuccess()
                && CompletableResultCode.ofAll(exporter.results).join(4, TimeUnit.SECONDS).isSuccess();
    }

    @Override public void close() {
        if (provider != null) provider.close();
    }

    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private final Collection<CompletableResultCode> results = new ConcurrentLinkedQueue<>();

        CheckedExporter(SpanExporter delegate) { this.delegate = delegate; }

        @Override public CompletableResultCode export(Collection<SpanData> spans) {
            var result = delegate.export(spans);
            results.add(result);
            return result;
        }
        @Override public CompletableResultCode flush() { return delegate.flush(); }
        @Override public CompletableResultCode shutdown() { return delegate.shutdown(); }
    }
}

