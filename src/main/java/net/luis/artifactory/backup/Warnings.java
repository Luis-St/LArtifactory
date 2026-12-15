package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * The warnings of an export or an import, at most {@link #MAX} are kept, so an archive with a million skipped rows does not produce a report of a million lines.<br>
 */
final class Warnings {
	
	static final int MAX = 100;
	private final List<String> warnings = new ArrayList<>();
	private long dropped;
	
	synchronized void add(@NonNull String warning) {
		if (this.warnings.size() < MAX) {
			this.warnings.add(warning);
		} else {
			this.dropped++;
		}
	}
	
	@NonNull
	synchronized List<String> list() {
		List<String> result = new ArrayList<>(this.warnings);
		if (this.dropped > 0) {
			result.add(this.dropped + " further warnings were left out");
		}
		return result;
	}
}
