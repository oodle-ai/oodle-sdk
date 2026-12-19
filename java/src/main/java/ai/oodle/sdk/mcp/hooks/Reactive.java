// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Carries the OpenTelemetry context through the Reactor pipelines of the MCP library.
 *
 * <p>The library runs a synchronous handler on a Reactor worker thread ({@code
 * subscribeOn(boundedElastic)}). The server span must be current there, so that the spans and
 * the outgoing HTTP calls of the handler are its children. The SDK subscribes to the library's
 * pipeline with the span current, and a schedule hook gives each task the context that was
 * current when the task was scheduled.
 */
public final class Reactive {

    /** The key of the schedule hook, so a second install replaces the first. */
    public static final String HOOK_KEY = "oodle-sdk-otel-context";

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private Reactive() {}

    /**
     * Install the schedule hook once in the process. A task keeps the context of the thread that
     * scheduled it; a task scheduled outside any span runs with no span, as before.
     */
    public static void installScheduleHook() {
        if (INSTALLED.compareAndSet(false, true)) {
            Schedulers.onScheduleHook(HOOK_KEY, task -> {
                Context context = Context.current();
                if (context == Context.root()) {
                    return task;
                }
                return () -> {
                    try (Scope ignored = context.makeCurrent()) {
                        task.run();
                    }
                };
            });
        }
    }

    /** Subscribe to {@code source} with {@code context} current. */
    public static <T> Mono<T> subscribeIn(Context context, Mono<T> source) {
        return new Mono<T>() {
            @Override
            public void subscribe(CoreSubscriber<? super T> actual) {
                try (Scope ignored = context.makeCurrent()) {
                    source.subscribe(actual);
                }
            }
        };
    }

    /** Subscribe to {@code source} with {@code context} current. */
    public static <T> Flux<T> subscribeIn(Context context, Flux<T> source) {
        return new Flux<T>() {
            @Override
            public void subscribe(CoreSubscriber<? super T> actual) {
                try (Scope ignored = context.makeCurrent()) {
                    source.subscribe(actual);
                }
            }
        };
    }
}
