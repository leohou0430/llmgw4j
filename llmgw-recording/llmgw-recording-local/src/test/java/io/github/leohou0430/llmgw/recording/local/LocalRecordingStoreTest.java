package io.github.leohou0430.llmgw.recording.local;

import io.github.leohou0430.llmgw.recording.RecordedEvent;
import io.github.leohou0430.llmgw.recording.RecordingEntry;
import io.github.leohou0430.llmgw.recording.RecordingHandle;
import io.github.leohou0430.llmgw.recording.RecordingOutcome;
import io.github.leohou0430.llmgw.recording.RecordingStart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalRecordingStoreTest {

	@TempDir
	Path directory;

	private static RecordingStart start(String requestId) {
		return new RecordingStart(requestId, "t1", "p1", "chat");
	}

	private static LocalRecordingStore store(Path directory) {
		return new LocalRecordingStore(directory, 64, Clock.systemUTC(), 7L * 24 * 3600 * 1000);
	}

	private Path body(String callId) {
		return directory.resolve(callId + ".jsonl");
	}

	private Path metadata(String callId) {
		return directory.resolve(callId + ".properties");
	}

	private List<String> outcomes(Path file) throws IOException {
		return Files.readAllLines(file, StandardCharsets.UTF_8)
			.stream()
			.filter(line -> line.contains("\"t\":\"outcome\""))
			.toList();
	}

	private void await(String description, BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + 2_000_000_000L;
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + description);
			}
			Thread.sleep(10);
		}
	}

	@Test
	void terminalOutcomeIsIdempotentAndNeverDowngraded() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("call-1"));
			handle.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "hello"));
			handle.finish(RecordingOutcome.COMPLETE);
			handle.finish(RecordingOutcome.INCOMPLETE);
			handle.close();
			store.close();
			List<String> outcomes = outcomes(body(handle.callId()));
			assertEquals(1, outcomes.size());
			assertTrue(outcomes.get(0).contains("\"o\":\"COMPLETE\""));
		}
	}

	@Test
	void closeWithoutFinishIsIncomplete() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("call-2"));
			handle.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "hi"));
			handle.close();
			store.close();
			assertTrue(outcomes(body(handle.callId())).get(0).contains("\"o\":\"INCOMPLETE\""));
		}
	}

	@Test
	void fullQueueDropsEventsAndDegradesTheOutcome() throws Exception {
		try (var store = new LocalRecordingStore(directory, 4, Clock.systemUTC(), 7L * 24 * 3600 * 1000)) {
			RecordingHandle handle = store.open(start("call-3"));
			for (int i = 0; i < 100_000; i++) {
				handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "evt-" + i));
			}
			handle.finish(RecordingOutcome.COMPLETE);
			store.close();
			assertTrue(store.droppedEvents() > 0);
			List<String> lines = Files.readAllLines(body(handle.callId()), StandardCharsets.UTF_8);
			assertTrue(lines.get(lines.size() - 1).contains("\"t\":\"outcome\""));
			assertTrue(lines.get(lines.size() - 1).contains("\"o\":\"INCOMPLETE\""));
			assertEquals(1, outcomes(body(handle.callId())).size());
		}
	}

	@Test
	void writeFailureOpensTheHealthGateBeforeNewSubmissions() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle inFlight = store.open(start("call-4a"));
			inFlight.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "before failure"));
			await("initial recording write", () -> Files.exists(body(inFlight.callId()))
					&& readBody(inFlight.callId()).contains("\"t\":\"event\""));
			Files.delete(body(inFlight.callId()));
			Files.createDirectory(body(inFlight.callId()));
			inFlight.append(RecordedEvent.now(RecordedEvent.Direction.RESPONSE, "should fail to write"));
			inFlight.finish(RecordingOutcome.COMPLETE);
			await("recording health gate", () -> !store.healthy());
			assertThrows(IllegalStateException.class, () -> store.open(start("call-4b")));
			Files.delete(body(inFlight.callId()));
		}
	}

	private String readBody(String callId) {
		try {
			return Files.readString(body(callId), StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			return "";
		}
	}

	@Test
	void restartRepairsOpenFilesAsIncompleteNeverAsComplete() throws Exception {
		Files.writeString(directory.resolve("call-5.jsonl"),
				"{\"t\":\"event\",\"d\":\"request\",\"p\":\"x\",\"at\":1}\n", StandardCharsets.UTF_8);
		Files.writeString(directory.resolve("call-6.jsonl"),
				"{\"t\":\"event\",\"p\":\"y\",\"at\":2}\n{\"t\":\"outcome\",\"o\":\"COMPLETE\"}\n",
				StandardCharsets.UTF_8);
		try (var store = store(directory)) {
			assertEquals(1, outcomes(directory.resolve("call-5.jsonl")).size());
			assertTrue(outcomes(directory.resolve("call-5.jsonl")).get(0).contains("INCOMPLETE"));
			assertEquals(1, outcomes(directory.resolve("call-6.jsonl")).size());
		}
		try (var store = store(directory)) {
			assertEquals(1, outcomes(directory.resolve("call-5.jsonl")).size());
			assertEquals(1, outcomes(directory.resolve("call-6.jsonl")).size());
			assertTrue(store.find("call-5").isEmpty());
			assertTrue(store.read("call-5").isEmpty());
		}
	}

	@Test
	void serverCallIdsAreUniqueAndOwnerSurvivesRestart() throws Exception {
		String firstId;
		String secondId;
		String thirdId;
		try (var store = store(directory)) {
			try (var first = store.open(start("same-request"))) {
				try (var second = store.open(new RecordingStart("same-request", "t2", "p2", "messages"))) {
					try (var third = store.open(start("same-request"))) {
						firstId = first.callId();
						secondId = second.callId();
						thirdId = third.callId();
						assertNotEquals("same-request", firstId);
						assertNotEquals(firstId, secondId);
						assertNotEquals(firstId, thirdId);
						assertNotEquals(secondId, thirdId);
						assertTrue(firstId.matches("rec-[0-9a-f-]{36}"));
						first.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "first"));
						second.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "second"));
						third.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "third"));
						first.finish(RecordingOutcome.COMPLETE);
						second.finish(RecordingOutcome.COMPLETE);
						third.finish(RecordingOutcome.COMPLETE);
					}
				}
			}
		}
		try (var store = store(directory)) {
			RecordingEntry first = store.find(firstId).orElseThrow();
			RecordingEntry second = store.find(secondId).orElseThrow();
			RecordingEntry third = store.find(thirdId).orElseThrow();
			assertEquals("t1", first.tenantId());
			assertEquals("p1", first.projectId());
			assertEquals("same-request", first.requestId());
			assertEquals("COMPLETE", first.outcome());
			assertEquals("t2", second.tenantId());
			assertEquals("p2", second.projectId());
			assertEquals("messages", second.kind());
			assertEquals(1L, third.eventLines());
			assertTrue(store.read(firstId).orElseThrow().contains("first"));
			assertFalse(store.read(firstId).orElseThrow().contains("second"));
			assertTrue(store.find("../escape").isEmpty());
			assertTrue(store.read("../escape").isEmpty());
		}
	}

	@Test
	void directoryHasOneRunningOwnerAndLockIsReleasedOnClose() throws Exception {
		try (var first = store(directory)) {
			assertThrows(IllegalStateException.class, () -> store(directory));
		}
		try (var restarted = store(directory)) {
			assertTrue(restarted.healthy());
		}
	}

	@Test
	void purgeDeletesExpiredBodyMetadataAndIndex() throws Exception {
		Clock fixed = Clock.fixed(Instant.parse("2026-11-18T00:00:00Z"), ZoneOffset.UTC);
		try (var store = new LocalRecordingStore(directory, 64, fixed, 7L * 24 * 3600 * 1000)) {
			String oldId;
			String freshId;
			try (var oldHandle = store.open(start("old"))) {
				oldId = oldHandle.callId();
				oldHandle.finish(RecordingOutcome.COMPLETE);
			}
			try (var freshHandle = store.open(start("fresh"))) {
				freshId = freshHandle.callId();
				freshHandle.finish(RecordingOutcome.COMPLETE);
			}
			await("terminal recording writes", () -> "COMPLETE".equals(store.find(oldId).orElseThrow().outcome())
					&& "COMPLETE".equals(store.find(freshId).orElseThrow().outcome()));
			Files.setLastModifiedTime(body(oldId), FileTime.from(Instant.parse("2026-11-10T00:00:00Z")));
			Files.setLastModifiedTime(body(freshId), FileTime.from(Instant.parse("2026-11-17T00:00:00Z")));
			assertTrue(store.owner(oldId).isEmpty());
			assertTrue(store.read(oldId).isEmpty());
			assertTrue(Files.exists(body(oldId)));
			assertEquals(1, store.purgeExpired());
			assertFalse(Files.exists(body(oldId)));
			assertFalse(Files.exists(metadata(oldId)));
			var terminalField = LocalRecordingStore.class.getDeclaredField("terminalFiles");
			terminalField.setAccessible(true);
			assertEquals(1, ((java.util.Set<?>) terminalField.get(store)).size(),
					"purge must remove terminal path index");
			assertTrue(store.find(oldId).isEmpty());
			assertTrue(store.read(oldId).isEmpty());
			assertTrue(Files.exists(body(freshId)));
			assertTrue(Files.exists(metadata(freshId)));
			assertTrue(store.find(freshId).isPresent());
		}
	}

	@Test
	void purgeKeepsActiveExpiredRecordingUntilTerminal() throws Exception {
		Clock fixed = Clock.fixed(Instant.parse("2026-11-18T00:00:00Z"), ZoneOffset.UTC);
		Instant expired = Instant.parse("2026-11-10T00:00:00Z");
		try (var store = new LocalRecordingStore(directory, 64, fixed, 7L * 24 * 3600 * 1000)) {
			try (RecordingHandle handle = store.open(start("active"))) {
				String callId = handle.callId();
				handle.append(RecordedEvent.now(RecordedEvent.Direction.REQUEST, "before purge"));
				await("active recording write", () -> readBody(callId).contains("before purge"));
				Files.setLastModifiedTime(body(callId), FileTime.from(expired));

				assertEquals(0, store.purgeExpired());
				assertTrue(Files.exists(body(callId)));
				assertTrue(Files.exists(metadata(callId)));
				assertEquals("active", store.owner(callId).orElseThrow().requestId());
				assertTrue(store.find(callId).isPresent());

				handle.append(RecordedEvent.now(RecordedEvent.Direction.RESPONSE, "after purge"));
				await("recording append after purge", () -> readBody(callId).contains("after purge"));
				handle.finish(RecordingOutcome.COMPLETE);
				await("active recording terminal write",
						() -> "COMPLETE".equals(store.find(callId).orElseThrow().outcome()));
				Files.setLastModifiedTime(body(callId), FileTime.from(expired));

				assertEquals(1, store.purgeExpired());
				assertFalse(Files.exists(body(callId)));
				assertFalse(Files.exists(metadata(callId)));
				assertTrue(store.find(callId).isEmpty());
				assertTrue(store.read(callId).isEmpty());
			}
		}
	}

	@Test
	void legacyFileWithoutOwnerMetadataIsNeverReadable() throws Exception {
		Files.writeString(directory.resolve("legacy.jsonl"),
				"{\"t\":\"event\",\"p\":\"secret\",\"at\":1}\n{\"t\":\"outcome\",\"o\":\"COMPLETE\"}\n",
				StandardCharsets.UTF_8);
		try (var store = store(directory)) {
			assertTrue(store.find("legacy").isEmpty());
			assertTrue(store.read("legacy").isEmpty());
		}
	}

	@Test
	void ownerLookupDoesNotReadTheBody() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("owner-only"));
			Files.delete(body(handle.callId()));
			var owner = store.owner(handle.callId()).orElseThrow();
			assertEquals("t1", owner.tenantId());
			assertEquals("p1", owner.projectId());
			assertThrows(IllegalStateException.class, () -> store.find(handle.callId()));
		}
	}

	@Test
	void truncatedTerminalLinesAreRepairedAsIncomplete() throws Exception {
		Files.writeString(directory.resolve("truncated.jsonl"), "{\"t\":\"outcome\",\"o\":\"COMPLETE\"",
				StandardCharsets.UTF_8);
		Files.writeString(directory.resolve("bad-tail.jsonl"),
				"{\"t\":\"outcome\",\"o\":\"COMPLETE\"}\n{\"t\":\"outcome\",\"o\":\"COMPLETE\"",
				StandardCharsets.UTF_8);
		try (var store = store(directory)) {
			for (String name : List.of("truncated", "bad-tail")) {
				List<String> terminal = outcomes(directory.resolve(name + ".jsonl"));
				assertEquals(1, terminal.size());
				assertTrue(terminal.get(0).contains("INCOMPLETE"));
			}
		}
	}

	@Test
	void repairPreservesCompleteUtf8EventsBeforeABadTail() throws Exception {
		String event = "{\"t\":\"event\",\"d\":\"request\",\"p\":\"你好🙂\",\"at\":1}\n";
		Path file = directory.resolve("utf8.jsonl");
		Files.writeString(file, event + "{\"t\":\"outcome\",\"o\":\"COMPLETE\"}\n" + "{\"t\":\"event\",\"p\":\"坏尾",
				StandardCharsets.UTF_8);
		try (var store = store(directory)) {
			String expected = event + "{\"t\":\"outcome\",\"o\":\"INCOMPLETE\"}\n";
			assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(file));
		}
	}

	@Test
	void mismatchedOwnerMetadataIsNeverReadable() throws Exception {
		String callId = "rec-00000000-0000-0000-0000-000000000000";
		Files.writeString(body(callId), "{\"t\":\"outcome\",\"o\":\"COMPLETE\"}\n", StandardCharsets.UTF_8);
		Files.writeString(metadata(callId), "callId=rec-11111111-1111-1111-1111-111111111111\n"
				+ "requestId=request\ntenantId=t1\nprojectId=p1\nkind=chat\n", StandardCharsets.UTF_8);
		try (var store = store(directory)) {
			assertTrue(store.find(callId).isEmpty());
			assertTrue(store.read(callId).isEmpty());
		}
	}

	@Test
	void singleOversizedEventIsDroppedAndCannotBeMarkedComplete() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("oversized-event"));
			handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "x".repeat(70_000)));
			handle.finish(RecordingOutcome.COMPLETE);
			store.close();
			assertEquals(1, store.droppedEvents());
			assertTrue(outcomes(body(handle.callId())).getFirst().contains("INCOMPLETE"));
		}
	}

	@Test
	void legacyReadRejectsAWholeBodyAboveItsBound() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("bounded-read"));
			Files.writeString(body(handle.callId()), "x".repeat(2 * 1024 * 1024) + "\n");
			assertThrows(IllegalStateException.class, () -> store.read(handle.callId()));
		}
	}

	@Test
	void largeRecordingCanRestartAndReadMetadataInSmallHeap() throws Exception {
		String callId;
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("large-file"));
			callId = handle.callId();
			handle.finish(RecordingOutcome.COMPLETE);
		}
		try (var channel = java.nio.channels.FileChannel.open(body(callId), java.nio.file.StandardOpenOption.WRITE)) {
			channel.truncate(0);
			channel.position(64L * 1024 * 1024 - 1);
			channel.write(java.nio.ByteBuffer.wrap(new byte[] { '\n' }));
		}
		Path log = directory.resolve("small-heap.log");
		Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-Xmx24m", "-cp", System.getProperty("java.class.path"), LargeRecordingProbe.class.getName(),
				directory.toString(), callId)
			.redirectErrorStream(true)
			.redirectOutput(log.toFile())
			.start();
		assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
		assertEquals(0, process.exitValue(), Files.readString(log));
	}

	public static final class LargeRecordingProbe {

		public static void main(String[] args) {
			try (var store = store(Path.of(args[0]))) {
				RecordingEntry entry = store.find(args[1]).orElseThrow();
				if (!entry.outcome().equals("INCOMPLETE") || entry.bytes() < 64L * 1024 * 1024) {
					throw new AssertionError(entry);
				}
			}
		}

	}

	@Test
	void pagesPreserveWholeUtf8LinesWithoutDuplicates() throws Exception {
		try (var store = store(directory)) {
			RecordingHandle handle = store.open(start("utf8-pages"));
			for (int i = 0; i < 9; i++) {
				handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "你好🙂-" + i));
			}
			handle.finish(RecordingOutcome.COMPLETE);
			store.close();
			StringBuilder rebuilt = new StringBuilder();
			long offset = 0;
			boolean done = false;
			while (!done) {
				var page = store.readPage(handle.callId(), offset, 150).orElseThrow();
				assertTrue(page.content().endsWith("\n"));
				assertFalse(page.content().contains("�"));
				assertTrue(page.nextOffset() > offset);
				rebuilt.append(page.content());
				offset = page.nextOffset();
				done = page.endOfFile();
			}
			assertEquals(Files.readString(body(handle.callId())), rebuilt.toString());
			assertThrows(IllegalArgumentException.class, () -> store.readPage(handle.callId(), 1, 150));
			assertThrows(IllegalArgumentException.class, () -> store.readPage(handle.callId(), 0, 1));
			assertThrows(IllegalArgumentException.class,
					() -> store.readPage(handle.callId(), offsetAfterEnd(body(handle.callId())), 150));
		}
	}

	private long offsetAfterEnd(Path file) {
		try {
			return Files.size(file) + 1;
		}
		catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void byteBudgetCountsDequeuedButBlockedWritesAndReleasesAfterDrain() throws Exception {
		try (var store = new LocalRecordingStore(directory, 1000, Clock.systemUTC(), 1000, 512, 256)) {
			RecordingHandle handle = store.open(start("byte-budget"));
			var field = LocalRecordingStore.class.getDeclaredField("writeLock");
			field.setAccessible(true);
			synchronized (field.get(store)) {
				for (int i = 0; i < 20; i++) {
					handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "x".repeat(100)));
				}
				assertTrue(store.queuedBytes() <= 512);
				assertTrue(store.droppedEvents() > 0);
			}
			handle.finish(RecordingOutcome.COMPLETE);
			store.close();
			assertEquals(0, store.queuedBytes());
			assertTrue(outcomes(body(handle.callId())).getLast().contains("INCOMPLETE"));
		}
	}

	@Test
	void purgeRemovesLateQueuedWritesWithoutResurrectingFiles() throws Exception {
		try (var store = new LocalRecordingStore(directory, 1000,
				Clock.fixed(Instant.now().plusSeconds(86400), ZoneOffset.UTC), 0, 170, 256)) {
			RecordingHandle handle = store.open(start("purged-queued"));
			var field = LocalRecordingStore.class.getDeclaredField("writeLock");
			field.setAccessible(true);
			synchronized (field.get(store)) {
				for (int i = 0; i < 20; i++) {
					handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "x".repeat(100)));
				}
				// The full byte budget forces a synchronous INCOMPLETE terminal.
				handle.finish(RecordingOutcome.COMPLETE);
				assertEquals(1, store.purgeExpired());
			}
			store.close();
			assertFalse(Files.exists(body(handle.callId())));
			assertFalse(Files.exists(metadata(handle.callId())));
			assertTrue(store.owner(handle.callId()).isEmpty());
			assertEquals(0, store.queuedBytes());
		}
	}

	@Test
	void aClosedHandleCannotQueueWorkAfterAnotherInstanceOwnsTheDirectory() throws Exception {
		var first = store(directory);
		RecordingHandle handle = first.open(start("late-close"));
		first.close();
		try (var second = store(directory)) {
			handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "late"));
			handle.finish(RecordingOutcome.COMPLETE);
			assertEquals(0, first.queuedBytes(), "closed writer must not retain late terminal work");
			assertEquals("INCOMPLETE", second.find(handle.callId()).orElseThrow().outcome());
			assertFalse(second.read(handle.callId()).orElseThrow().contains("late"));
		}
	}

	@Test
	void closeCannotCrossAnAppendThatIsEnteringTheQueue() throws Exception {
		var store = store(directory);
		RecordingHandle handle = store.open(start("append-close-race"));
		var offered = new java.util.concurrent.CountDownLatch(1);
		var releaseOffer = new java.util.concurrent.CountDownLatch(1);
		var closeRequested = new java.util.concurrent.CountDownLatch(1);
		var queueField = LocalRecordingStore.class.getDeclaredField("queue");
		queueField.setAccessible(true);
		@SuppressWarnings("unchecked")
		var delegate = (java.util.concurrent.BlockingQueue<Object>) queueField.get(store);
		var gatedQueue = new java.util.concurrent.ArrayBlockingQueue<Object>(16) {
			@Override
			public boolean offer(Object line) {
				offered.countDown();
				try {
					if (!releaseOffer.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
						throw new AssertionError("queue gate was not released");
					}
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
				return delegate.offer(line);
			}

			@Override
			public Object poll(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
				return delegate.poll(timeout, unit);
			}

			@Override
			public Object poll() {
				return delegate.poll();
			}
		};
		queueField.set(store, gatedQueue);
		var closedField = LocalRecordingStore.class.getDeclaredField("closed");
		closedField.setAccessible(true);
		var closed = (java.util.concurrent.atomic.AtomicBoolean) closedField.get(store);
		Thread append = new Thread(() -> handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "raced")));
		Thread close = new Thread(() -> {
			closeRequested.countDown();
			store.close();
		});
		try {
			append.start();
			assertTrue(offered.await(2, java.util.concurrent.TimeUnit.SECONDS));
			close.start();
			assertTrue(closeRequested.await(2, java.util.concurrent.TimeUnit.SECONDS));
			await("close contends with pending enqueue",
					() -> closed.get() || close.getState() == Thread.State.BLOCKED);
			assertFalse(closed.get(), "close must not terminate its writer before an entering enqueue is resolved");
		}
		finally {
			releaseOffer.countDown();
			append.join(5000);
			close.join(5000);
			store.close();
		}
		assertFalse(append.isAlive());
		assertFalse(close.isAlive());
		assertEquals(0, store.queuedBytes());
		try (var restarted = store(directory)) {
			assertTrue(restarted.healthy());
		}
	}

	@Test
	void aWriterThatFinishesAfterCloseTimeoutEventuallyReleasesOwnership() throws Exception {
		var first = store(directory);
		RecordingHandle handle = first.open(start("slow-close"));
		var field = LocalRecordingStore.class.getDeclaredField("writeLock");
		field.setAccessible(true);
		Thread close = new Thread(first::close);
		synchronized (field.get(first)) {
			handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "blocked writer"));
			handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "queued second event"));
			handle.append(RecordedEvent.now(RecordedEvent.Direction.EVENT, "queued third event"));
			close.start();
			close.join(6000);
			assertFalse(close.isAlive());
			assertFalse(first.healthy());
			assertThrows(IllegalStateException.class, () -> store(directory),
					"ownership must remain exclusive while the old writer can still write");
		}
		await("eventual directory ownership release", () -> {
			try (var second = store(directory)) {
				return second.healthy();
			}
			catch (IllegalStateException stillOwned) {
				return false;
			}
		});
		var writerField = LocalRecordingStore.class.getDeclaredField("writer");
		writerField.setAccessible(true);
		var writer = (java.util.concurrent.ExecutorService) writerField.get(first);
		assertTrue(writer.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS));
		var queueField = LocalRecordingStore.class.getDeclaredField("queue");
		queueField.setAccessible(true);
		assertTrue(((java.util.concurrent.BlockingQueue<?>) queueField.get(first)).isEmpty(),
				"a stopped writer must release all queued payload references");
		assertEquals(0, first.queuedBytes());
	}

}
