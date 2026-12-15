package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The progress of a running export or import, read by the list of archives while the operation writes it.<br>
 */
public final class Progress {

	private final AtomicLong done = new AtomicLong();
	private final AtomicLong total = new AtomicLong();
	private volatile String phase = "waiting";

	public void phase(@NonNull String phase) {
		this.phase = Objects.requireNonNull(phase, "Phase must not be null");
	}

	public void total(long total) {
		this.total.set(Math.max(0, total));
	}

	public void add(long bytes) {
		this.done.addAndGet(bytes);
	}

	@NonNull
	public Snapshot snapshot() {
		long total = this.total.get();
		return new Snapshot(this.phase, Math.min(this.done.get(), total == 0 ? this.done.get() : total), total);
	}

	/**
	 * @param phase What the operation does right now, e.g. {@code blobs}
	 * @param done The bytes processed so far
	 * @param total The bytes the operation processes in all, 0 if unknown
	 */
	public record Snapshot(@NonNull String phase, long done, long total) {}
}
