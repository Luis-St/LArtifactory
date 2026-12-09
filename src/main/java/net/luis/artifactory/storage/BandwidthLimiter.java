package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Limits the bytes per second read through it, shared by all threads of a storage migration.<br>
 * The limit is read for every chunk, so a changed setting applies to a running migration.<br>
 */
public final class BandwidthLimiter {
	
	private final LongSupplier bytesPerSecond;
	private long nextFree = System.nanoTime();
	
	/**
	 * @param bytesPerSecond The current limit, 0 or less for no limit
	 */
	public BandwidthLimiter(@NonNull LongSupplier bytesPerSecond) {
		this.bytesPerSecond = Objects.requireNonNull(bytesPerSecond, "Bytes per second must not be null");
	}
	
	/**
	 * Waits until the bytes may be transferred.<br>
	 */
	public void acquire(long bytes) throws InterruptedIOException {
		long limit = this.bytesPerSecond.getAsLong();
		if (limit <= 0 || bytes <= 0) {
			return;
		}
		long wait;
		synchronized (this) {
			long now = System.nanoTime();
			long start = Math.max(now, this.nextFree);
			this.nextFree = start + (long) (bytes * 1_000_000_000.0 / limit);
			wait = start - now;
		}
		if (wait > 0) {
			try {
				Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new InterruptedIOException("Interrupted while waiting for the bandwidth limit");
			}
		}
	}
	
	/**
	 * Wraps a stream so reading from it is limited.<br>
	 */
	@NonNull
	public InputStream limit(@NonNull InputStream input) {
		return new FilterInputStream(input) {
			@Override
			public int read() throws IOException {
				int value = super.read();
				if (value >= 0) {
					BandwidthLimiter.this.acquire(1);
				}
				return value;
			}
			
			@Override
			public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
				int read = super.read(buffer, offset, length);
				if (read > 0) {
					BandwidthLimiter.this.acquire(read);
				}
				return read;
			}
		};
	}
}
