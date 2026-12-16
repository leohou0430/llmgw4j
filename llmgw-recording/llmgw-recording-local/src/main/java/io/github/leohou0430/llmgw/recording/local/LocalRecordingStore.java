package io.github.leohou0430.llmgw.recording.local;

import io.github.leohou0430.llmgw.recording.RecordedEvent;
import io.github.leohou0430.llmgw.recording.RecordingEntry;
import io.github.leohou0430.llmgw.recording.RecordingHandle;
import io.github.leohou0430.llmgw.recording.RecordingOutcome;
import io.github.leohou0430.llmgw.recording.RecordingOwner;
import io.github.leohou0430.llmgw.recording.RecordingPage;
import io.github.leohou0430.llmgw.recording.RecordingStart;
import io.github.leohou0430.llmgw.recording.RecordingStore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地（单节点）正文记录存储：每调用一个 JSONL 文件，单写线程 + 有界队列（满即丢弃事件、终态降级 INCOMPLETE，绝不反压数据面）。
 *
 * <p>
 * 故障闸门（显式）：写线程落盘失败 → {@code healthy=false}，新调用 {@link #open} 在提交前拒绝；在途句柄继续记录、终态
 * INCOMPLETE。进程重启 时修复无终态行的 OPEN 文件为 INCOMPLETE（绝不误标 COMPLETE）。
 *
 * <p>
 * 保留策略：{@code purgeExpired()} 按 {@code now-retentionMs} 删除已确认终态的正文及其 owner 元数据，
 * 不触碰账务/审计/未知预留。
 */
public final class LocalRecordingStore implements RecordingStore, AutoCloseable {

	private static final String METADATA_SUFFIX = ".properties";

	public static final int MAX_PAGE_BYTES = 1024 * 1024;

	private static final long DEFAULT_QUEUE_BYTES = 16L * 1024 * 1024;

	private static final int DEFAULT_EVENT_BYTES = 64 * 1024;

	private final long maxQueueBytes;

	private final int maxEventBytes;

	private final AtomicLong queuedBytes = new AtomicLong();

	private final Path directory;

	private final BlockingQueue<Line> queue;

	private final ExecutorService writer;

	private final Clock clock;

	private final long retentionMs;

	private long minFreeBytes;

	private Iterator<Path> candidates;

	private final AtomicBoolean healthy = new AtomicBoolean(true);

	private final AtomicBoolean closed = new AtomicBoolean(false);

	private final AtomicBoolean ownershipReleased = new AtomicBoolean();

	private final AtomicLong dropped = new AtomicLong();

	private final Map<String, IndexedRecording> recordings = new ConcurrentHashMap<>();

	private final Set<Path> terminalFiles = ConcurrentHashMap.newKeySet();

	private final Object writeLock = new Object();

	private final FileChannel ownershipChannel;

	private final FileLock ownership;

	/** 待写UTF-8完整行；outcome非空表示终态，payload用于队列字节预算。 */
	private record Line(String callId, byte[] payload, RecordingOutcome outcome) {
	}

	private record IndexedRecording(String callId, String requestId, String tenantId, String projectId, String kind) {
	}

	LocalRecordingStore(Path directory, int queueCapacity, Clock clock, long retentionMs, long minFreeBytes) {
		this(directory, queueCapacity, clock, retentionMs);
		this.minFreeBytes = minFreeBytes;
	}

	public LocalRecordingStore(Path directory, int queueCapacity, Clock clock, long retentionMs) {
		this(directory, queueCapacity, clock, retentionMs, DEFAULT_QUEUE_BYTES, DEFAULT_EVENT_BYTES);
	}

	public LocalRecordingStore(Path directory, int queueCapacity, Clock clock, long retentionMs, long maxQueueBytes,
			int maxEventBytes) {
		if (maxQueueBytes < 1 || maxEventBytes < 1 || maxEventBytes > MAX_PAGE_BYTES) {
			throw new IllegalArgumentException("positive queue bytes and event bytes <= 1MiB required");
		}
		this.maxQueueBytes = maxQueueBytes;
		this.maxEventBytes = maxEventBytes;
		this.directory = directory.toAbsolutePath().normalize();
		this.queue = new ArrayBlockingQueue<>(Math.max(16, queueCapacity));
		this.clock = clock == null ? Clock.systemUTC() : clock;
		this.retentionMs = retentionMs;
		FileChannel channel = null;
		FileLock acquired = null;
		try {
			Files.createDirectories(this.directory);
			restrictToOwner(this.directory);
			channel = FileChannel.open(this.directory.resolve(".recording.lock"), StandardOpenOption.CREATE,
					StandardOpenOption.WRITE);
			try {
				acquired = channel.tryLock();
			}
			catch (OverlappingFileLockException failure) {
				throw new IllegalStateException("recording directory is owned by another running instance", failure);
			}
			if (acquired == null) {
				throw new IllegalStateException("recording directory is owned by another running instance");
			}
			repairOpenFiles();
			this.ownershipChannel = channel;
			this.ownership = acquired;
		}
		catch (IOException | RuntimeException e) {
			try {
				if (acquired != null) {
					acquired.release();
				}
			}
			catch (IOException releaseFailed) {
				e.addSuppressed(releaseFailed);
			}
			try {
				if (channel != null) {
					channel.close();
				}
			}
			catch (IOException closeFailed) {
				e.addSuppressed(closeFailed);
			}
			if (e instanceof IllegalStateException already) {
				throw already;
			}
			throw new IllegalStateException("cannot initialize recording directory " + this.directory, e);
		}
		this.writer = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "llmgw-recording-writer");
			t.setDaemon(true);
			return t;
		});
		this.writer.submit(this::drainLoop);
	}

	private static void restrictToOwner(Path dir) throws IOException {
		try {
			Files.setPosixFilePermissions(dir, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
					PosixFilePermission.OWNER_EXECUTE));
		}
		catch (UnsupportedOperationException ignored) {
			// 非 POSIX 文件系统无法限制目录权限。
		}
	}

	/** 重启修复：只认完整终态行；截断坏尾并补 INCOMPLETE。没有 owner 元数据的旧文件保持不可读。 */
	private void repairOpenFiles() throws IOException {
		loadRecordings();
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.jsonl")) {
			for (Path file : files) {
				repairFile(file);
			}
		}
		catch (IOException scanFailed) {
			healthy.set(false);
		}
	}

	private void repairFile(Path file) throws IOException {
		try (var channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
			long size = channel.size();
			long completeEnd = previousNewline(channel, size) + 1;
			int tailSize = (int) Math.min(128, completeEnd);
			ByteBuffer tail = ByteBuffer.allocate(tailSize);
			channel.position(completeEnd - tailSize);
			while (tail.hasRemaining() && channel.read(tail) > 0) {
			}
			String suffix = new String(tail.array(), StandardCharsets.ISO_8859_1);
			int previous = suffix.lastIndexOf('\n', suffix.length() - 2);
			String last = suffix.substring(previous + 1);
			if (last.endsWith("\n")) {
				last = last.substring(0, last.length() - 1);
			}
			String outcome = outcomeOf(last);
			if (completeEnd == size && outcome != null) {
				terminalFiles.add(file);
				return;
			}
			long truncateAt = outcome == null ? completeEnd : completeEnd - tailSize + previous + 1;
			channel.truncate(truncateAt);
		}
		appendOutcomeLine(file, RecordingOutcome.INCOMPLETE);
	}

	/** 后向扫描只保留8KiB；即使坏尾是超大单行，也不把整行或整文件放入堆。 */
	private static long previousNewline(FileChannel channel, long before) throws IOException {
		ByteBuffer chunk = ByteBuffer.allocate(8192);
		while (before > 0) {
			long start = Math.max(0, before - chunk.capacity());
			chunk.clear().limit((int) (before - start));
			channel.position(start);
			while (chunk.hasRemaining() && channel.read(chunk) > 0) {
			}
			for (int i = chunk.position() - 1; i >= 0; i--) {
				if (chunk.get(i) == '\n') {
					return start + i;
				}
			}
			before = start;
		}
		return -1;
	}

	private static String outcomeOf(String line) {
		if (line.equals("{\"t\":\"outcome\",\"o\":\"COMPLETE\"}")) {
			return "COMPLETE";
		}
		if (line.equals("{\"t\":\"outcome\",\"o\":\"INCOMPLETE\"}")) {
			return "INCOMPLETE";
		}
		return null;
	}

	private void loadRecordings() throws IOException {
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + METADATA_SUFFIX)) {
			for (Path metadata : files) {
				String name = metadata.getFileName().toString();
				String callId = name.substring(0, name.length() - METADATA_SUFFIX.length());
				if (!safeCallId(callId) || !Files.exists(bodyFile(callId))) {
					continue;
				}
				Properties values = new Properties();
				try (var reader = Files.newBufferedReader(metadata, StandardCharsets.UTF_8)) {
					values.load(reader);
				}
				if (!callId.equals(values.getProperty("callId"))) {
					continue;
				}
				String requestId = values.getProperty("requestId");
				String tenantId = values.getProperty("tenantId");
				String projectId = values.getProperty("projectId");
				String kind = values.getProperty("kind");
				if (requestId == null || tenantId == null || projectId == null || kind == null) {
					continue;
				}
				recordings.put(callId, new IndexedRecording(callId, requestId, tenantId, projectId, kind));
			}
		}
	}

	private synchronized boolean enqueue(Line line) {
		if (closed.get()) {
			return false;
		}
		int bytes = line.payload().length;
		long held;
		do {
			held = queuedBytes.get();
			if (bytes > maxQueueBytes - held) {
				return false;
			}
		}
		while (!queuedBytes.compareAndSet(held, held + bytes));
		if (!queue.offer(line)) {
			queuedBytes.addAndGet(-bytes);
			return false;
		}
		return true;
	}

	private void drainLoop() {
		try {
			while (true) {
				Line line;
				try {
					line = queue.poll(500, TimeUnit.MILLISECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
				if (line == null) {
					if (closed.get()) {
						return;
					}
					continue;
				}
				try {
					Path file = bodyFile(line.callId());
					synchronized (writeLock) {
						// 已清理的owner不可复活；终态之后的排队事件/重复终态不可再写。
						if (!recordings.containsKey(line.callId()) || terminalFiles.contains(file)) {
							continue;
						}
						if (line.outcome() != null) {
							appendOutcomeLine(file, healthy.get() ? line.outcome() : RecordingOutcome.INCOMPLETE);
						}
						else {
							Files.write(file, line.payload(), StandardOpenOption.APPEND);
						}
					}
				}
				catch (IOException failed) {
					healthy.set(false);
					discardQueue();
				}
				finally {
					queuedBytes.addAndGet(-line.payload().length);
				}
			}
		}
		finally {
			// shutdownNow可在下一次poll时直接中断；退出前释放尚未消费的payload和对应字节。
			discardQueue();
			if (closed.get()) {
				releaseOwnership();
			}
		}
	}

	private void discardQueue() {
		Line discarded;
		while ((discarded = queue.poll()) != null) {
			queuedBytes.addAndGet(-discarded.payload().length);
		}
	}

	/** 与close共用生命周期锁；终态直接落盘的后备路径也不能越过目录所有权释放。 */
	private synchronized void enqueueTerminal(String callId, Path file, RecordingOutcome outcome) {
		if (closed.get()) {
			return;
		}
		if (!enqueue(new Line(callId, outcomeBytes(outcome), outcome))) {
			appendOutcomeLine(file, RecordingOutcome.INCOMPLETE);
		}
	}

	private void appendOutcomeLine(Path file, RecordingOutcome outcome) {
		synchronized (writeLock) {
			try {
				if (terminalFiles.contains(file)) {
					return;
				}
				Files.write(file, outcomeBytes(outcome), StandardOpenOption.APPEND);
				terminalFiles.add(file);
			}
			catch (IOException ignored) {
				healthy.set(false);
			}
		}
	}

	@Override
	public synchronized RecordingHandle open(RecordingStart start) {
		if (closed.get()) {
			throw new IllegalStateException("recording store is closed");
		}
		if (!healthy.get()) {
			throw new IllegalStateException("recording store is unhealthy after a write failure");
		}
		String callId = "rec-" + UUID.randomUUID();
		Path file = bodyFile(callId);
		try {
			if (minFreeBytes > 0 && Files.getFileStore(directory).getUsableSpace() < minFreeBytes) {
				throw new IllegalStateException("recording disk reserve reached");
			}
			Files.createFile(file);
			writeMetadata(callId, start);
			recordings.put(callId,
					new IndexedRecording(callId, start.requestId(), start.tenantId(), start.projectId(), start.kind()));
		}
		catch (IOException failed) {
			healthy.set(false);
			try {
				Files.deleteIfExists(file);
				Files.deleteIfExists(metadataFile(callId));
			}
			catch (IOException cleanupFailed) {
				failed.addSuppressed(cleanupFailed);
			}
			throw new IllegalStateException("cannot open recording " + callId, failed);
		}
		return new LocalHandle(callId, file);
	}

	private void writeMetadata(String callId, RecordingStart start) throws IOException {
		Properties values = new Properties();
		values.setProperty("callId", callId);
		values.setProperty("requestId", start.requestId());
		values.setProperty("tenantId", start.tenantId());
		values.setProperty("projectId", start.projectId());
		values.setProperty("kind", start.kind());
		try (var writer = Files.newBufferedWriter(metadataFile(callId), StandardCharsets.UTF_8,
				StandardOpenOption.CREATE_NEW)) {
			values.store(writer, null);
		}
	}

	@Override
	public Optional<RecordingOwner> owner(String callId) {
		if (!visible(callId)) {
			return Optional.empty();
		}
		IndexedRecording indexed = recordings.get(callId);
		return Optional.ofNullable(indexed)
			.map(i -> new RecordingOwner(i.callId(), i.requestId(), i.tenantId(), i.projectId(), i.kind()));
	}

	@Override
	public Optional<RecordingEntry> find(String callId) {
		synchronized (writeLock) {
			IndexedRecording indexed = recordings.get(callId);
			if (indexed == null || !visible(callId)) {
				return Optional.empty();
			}
			long eventLines = 0;
			String outcome = "OPEN";
			// 只累计每行前128字节，超大历史单行不会触发readLine的无界分配。
			try (var input = Files.newInputStream(bodyFile(callId))) {
				byte[] chunk = new byte[8192];
				byte[] prefix = new byte[128];
				int prefixLength = 0;
				int count;
				while ((count = input.read(chunk)) != -1) {
					for (int i = 0; i < count; i++) {
						if (chunk[i] == '\n') {
							String line = new String(prefix, 0, prefixLength, StandardCharsets.ISO_8859_1);
							if (line.contains("\"t\":\"event\"")) {
								eventLines++;
							}
							String terminal = outcomeOf(line);
							if (terminal != null) {
								outcome = terminal;
							}
							prefixLength = 0;
						}
						else if (prefixLength < prefix.length) {
							prefix[prefixLength++] = chunk[i];
						}
					}
				}
				return Optional.of(new RecordingEntry(callId, indexed.requestId(), indexed.tenantId(),
						indexed.projectId(), indexed.kind(), eventLines, outcome, Files.size(bodyFile(callId))));
			}
			catch (IOException failed) {
				throw new IllegalStateException("cannot read recording metadata " + callId, failed);
			}
		}
	}

	@Override
	public Optional<String> read(String callId) {
		try {
			return readPage(callId, 0, MAX_PAGE_BYTES).map(page -> {
				if (!page.endOfFile()) {
					throw new IllegalStateException("recording exceeds legacy read limit; use readPage");
				}
				return page.content();
			});
		}
		catch (IllegalArgumentException oversizedLine) {
			throw new IllegalStateException("recording exceeds legacy read limit; use bounded pages", oversizedLine);
		}
	}

	@Override
	public Optional<RecordingPage> readPage(String callId, long offset, int maxBytes) {
		if (offset < 0 || maxBytes < 1 || maxBytes > MAX_PAGE_BYTES) {
			throw new IllegalArgumentException("offset >= 0 and maxBytes between 1 and 1048576 required");
		}
		synchronized (writeLock) {
			if (!visible(callId)) {
				return Optional.empty();
			}
			try (var channel = FileChannel.open(bodyFile(callId), StandardOpenOption.READ)) {
				long size = channel.size();
				if (offset > size) {
					throw new IllegalArgumentException("offset is past recording end");
				}
				if (offset > 0) {
					ByteBuffer previous = ByteBuffer.allocate(1);
					channel.position(offset - 1);
					channel.read(previous);
					if (previous.get(0) != '\n') {
						throw new IllegalArgumentException("offset must be a complete JSONL line boundary");
					}
				}
				channel.position(offset);
				ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(maxBytes + 1L, size - offset));
				while (buffer.hasRemaining() && channel.read(buffer) > 0) {
				}
				int end = Math.min(maxBytes, buffer.position());
				while (end > 0 && buffer.get(end - 1) != '\n') {
					end--;
				}
				if (end == 0 && size > offset) {
					throw new IllegalArgumentException("recording line exceeds maxBytes or has an incomplete tail");
				}
				buffer.flip().limit(end);
				String content = StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(buffer)
					.toString();
				return Optional.of(new RecordingPage(content, offset + end, offset + end == size));
			}
			catch (IOException failed) {
				throw new IllegalStateException("cannot read recording page " + callId, failed);
			}
		}
	}

	private static byte[] outcomeBytes(RecordingOutcome outcome) {
		return ("{\"t\":\"outcome\",\"o\":\"" + outcome.name() + "\"}\n").getBytes(StandardCharsets.UTF_8);
	}

	private Path bodyFile(String callId) {
		return directory.resolve(callId + ".jsonl");
	}

	private Path metadataFile(String callId) {
		return directory.resolve(callId + METADATA_SUFFIX);
	}

	private static boolean safeCallId(String callId) {
		return callId != null && callId.matches("rec-[0-9a-fA-F-]{36}");
	}

	private final class LocalHandle implements RecordingHandle {

		private final String callId;

		private final Path file;

		private final AtomicBoolean finished = new AtomicBoolean(false);

		private volatile boolean degraded;

		LocalHandle(String callId, Path file) {
			this.callId = callId;
			this.file = file;
		}

		@Override
		public String callId() {
			return callId;
		}

		@Override
		public synchronized void append(RecordedEvent event) {
			if (finished.get() || closed.get()) {
				return;
			}
			if (event.payload().length() > maxEventBytes) {
				degraded = true;
				dropped.incrementAndGet();
				return;
			}
			String sanitized = RecordingSanitizer.sanitize(event.payload());
			String line = "{\"t\":\"event\",\"d\":\"" + event.direction().name().toLowerCase(Locale.ROOT) + "\",\"p\":"
					+ jsonString(sanitized) + ",\"at\":" + event.atMs() + "}";
			byte[] encoded = (line + "\n").getBytes(StandardCharsets.UTF_8);
			if (encoded.length > maxEventBytes || !enqueue(new Line(callId, encoded, null))) {
				degraded = true;
				dropped.incrementAndGet();
			}
		}

		@Override
		public synchronized void finish(RecordingOutcome outcome) {
			if (closed.get() || !finished.compareAndSet(false, true)) {
				return;
			}
			RecordingOutcome effective = (degraded || !healthy.get()) && outcome == RecordingOutcome.COMPLETE
					? RecordingOutcome.INCOMPLETE : outcome;
			enqueueTerminal(callId, file, effective);
		}

		@Override
		public void close() {
			finish(RecordingOutcome.INCOMPLETE);
		}

	}

	private static String jsonString(String value) {
		StringBuilder sb = new StringBuilder(value.length() + 16);
		sb.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				default -> {
					if (c < 0x20) {
						sb.append(String.format("\\u%04x", (int) c));
					}
					else {
						sb.append(c);
					}
				}
			}
		}
		sb.append('"');
		return sb.toString();
	}

	@Override
	public boolean healthy() {
		return healthy.get() && !closed.get();
	}

	@Override
	public synchronized int purgeExpired() {
		if (closed.get())
			return 0;
		if (candidates == null || !candidates.hasNext())
			candidates = terminalFiles.iterator();
		int purged = 0;
		IOException failure = null;
		for (int i = 0; i < 256 && candidates.hasNext(); i++) {
			Path file = candidates.next();
			String name = file.getFileName().toString();
			String callId = name.substring(0, name.length() - ".jsonl".length());
			try {
				if (!expired(file))
					continue;
				synchronized (writeLock) {
					if (!terminalFiles.contains(file) || !expired(file))
						continue;
					if (safeCallId(callId))
						Files.deleteIfExists(metadataFile(callId));
					Files.deleteIfExists(file);
					recordings.remove(callId);
					terminalFiles.remove(file);
					purged++;
				}
			}
			catch (IOException e) {
				failure = e;
			}
		}
		if (failure != null)
			throw new IllegalStateException("recording purge failed", failure);
		return purged;
	}

	private boolean expired(Path file) throws IOException {
		return Files.getLastModifiedTime(file).toMillis() <= clock.millis() - retentionMs;
	}

	private boolean visible(String id) {
		if (!recordings.containsKey(id))
			return false;
		Path file = bodyFile(id);
		try {
			return !terminalFiles.contains(file) || !expired(file);
		}
		catch (IOException failure) {
			return false;
		}
	}

	@Override
	public synchronized void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		writer.shutdown();
		boolean terminated;
		try {
			terminated = writer.awaitTermination(2, TimeUnit.SECONDS);
			if (!terminated) {
				writer.shutdownNow();
				terminated = writer.awaitTermination(2, TimeUnit.SECONDS);
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			writer.shutdownNow();
			terminated = false;
		}
		if (!terminated) {
			healthy.set(false);
			return;
		}
		releaseOwnership();
	}

	/** writer已完成所有写入后释放，不取生命周期锁，避免与close等待writer形成死锁。 */
	private void releaseOwnership() {
		if (!ownershipReleased.compareAndSet(false, true)) {
			return;
		}
		try {
			ownership.release();
		}
		catch (IOException ignored) {
			// channel关闭仍会释放锁。
		}
		finally {
			try {
				ownershipChannel.close();
			}
			catch (IOException ignored) {
				// 所有写入已停止，关闭失败不再启动新写入。
			}
		}
	}

	/** 测试与运维可见：有界丢弃计数。 */
	public long queuedBytes() {
		return queuedBytes.get();
	}

	public long droppedEvents() {
		return dropped.get();
	}

}
