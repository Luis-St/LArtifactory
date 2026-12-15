package net.luis.artifactory.integrity;

import org.jspecify.annotations.NonNull;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Limits the read rate of the integrity check, it sleeps once more bytes were read than the rate allows for the elapsed time.<br>
 * The rate is averaged over the whole run, so a pause (e.g. while the database is queried) is made up by a short burst afterwards.<br>
 */
final class Throttle {
	
	private final long bytesPerSecond;
	private final LongSupplier nanoTime;
	private final Sleeper sleeper;
	private final long start;
	private long bytes;
	
	/**
	 * @param bytesPerSecond The maximum rate, 0 for no limit
	 */
	Throttle(long bytesPerSecond) {
		this(bytesPerSecond, System::nanoTime, Thread::sleep);
	}
	
	Throttle(long bytesPerSecond, @NonNull LongSupplier nanoTime, @NonNull Sleeper sleeper) {
		this.bytesPerSecond = Math.max(0, bytesPerSecond);
		this.nanoTime = Objects.requireNonNull(nanoTime, "Time source must not be null");
		this.sleeper = Objects.requireNonNull(sleeper, "Sleeper must not be null");
		this.start = nanoTime.getAsLong();
	}
	
	/**
	 * Records read bytes and waits until the rate allows them.<br>
	 *
	 * @throws InterruptedException If the thread was interrupted while waiting, the scheduler interrupts its jobs when the server stops
	 */
	void acquire(long read) throws InterruptedException {
		this.bytes += read;
		if (this.bytesPerSecond <= 0) {
			return;
		}
		long due = this.start + (long) ((double) this.bytes / this.bytesPerSecond * 1_000_000_000L);
		long wait = due - this.nanoTime.getAsLong();
		if (wait >= 1_000_000L) {
			this.sleeper.sleep(wait / 1_000_000L);
		}
	}
	
	long bytes() {
		return this.bytes;
	}
	
	/**
	 * Waits for a number of milliseconds.<br>
	 */
	@FunctionalInterface
	interface Sleeper {
		
		void sleep(long millis) throws InterruptedException;
	}
}
