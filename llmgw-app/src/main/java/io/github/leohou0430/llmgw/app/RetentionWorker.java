package io.github.leohou0430.llmgw.app;

import io.github.leohou0430.llmgw.persistence.PayloadRecordStore;
import io.github.leohou0430.llmgw.recording.RecordingStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Owned by the runtime. Construct after stores so shutdown drains before they close. */
final class RetentionWorker implements AutoCloseable {

	private final java.util.concurrent.ScheduledExecutorService executor = Executors
		.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("llmgw-retention").daemon().factory());

	private final AtomicLong oldest = new AtomicLong();

	private final PayloadRecordStore payloads;

	private final RecordingStore recordings;

	private final MeterRegistry registry;

	RetentionWorker(PayloadRecordStore payloads, RecordingStore recordings, MeterRegistry registry) {
		this.payloads = payloads;
		this.recordings = recordings;
		this.registry = registry;
		if (registry != null) {
			registry.gauge("llmgw.payload.oldest.expired.ms", oldest);
			if (recordings != null)
				registry.gauge("llmgw.recording.dropped", recordings, RecordingStore::droppedEvents);
		}
		executor.scheduleWithFixedDelay(this::run, 5, 30, TimeUnit.SECONDS);
	}

	void run() {
		long now = System.currentTimeMillis();
		purge("payload", () -> {
			int count = payloads.purgeExpired(now);
			long first = payloads.oldestExpired(now);
			oldest.set(first == 0 ? 0 : now - first);
			return count;
		});
		if (recordings != null)
			purge("recording", recordings::purgeExpired);
	}

	private void purge(String store, java.util.function.IntSupplier action) {
		try {
			int deleted = action.getAsInt();
			if (registry != null)
				registry.counter("llmgw.retention.deleted", "store", store).increment(deleted);
		}
		catch (RuntimeException error) {
			if (registry != null)
				registry.counter("llmgw.retention.failures", "store", store).increment();
			System.getLogger(RetentionWorker.class.getName())
				.log(System.Logger.Level.WARNING, "Retention failed for " + store, error);
		}
	}

	@Override
	public void close() {
		executor.close();
	}

}
