package net.luis.artifactory.settings;

import org.jspecify.annotations.NonNull;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * The type of a {@link Setting}: how its value is read from a json request, stored as text and constrained.<br>
 * A value that does not fit the type is rejected with an {@link IllegalArgumentException} whose message is shown to the administrator.<br>
 *
 * @param <T> The java type of the value
 */
public sealed interface SettingType<T> permits SettingType.Flag, SettingType.Number, SettingType.Choice, SettingType.Text {
	
	/**
	 * The name of the type in the api, {@code boolean}, {@code number}, {@code choice} or {@code text}.<br>
	 */
	@NonNull
	String id();
	
	/**
	 * Reads a value from its stored text form.<br>
	 *
	 * @throws IllegalArgumentException If the stored value does not fit the type (any more)
	 */
	@NonNull
	T parse(@NonNull String stored);
	
	@NonNull
	default String format(@NonNull T value) {
		return value.toString();
	}
	
	/**
	 * Reads and validates a value of a json request, null is handled by the caller and resets the setting.<br>
	 *
	 * @throws IllegalArgumentException If the value does not fit the type
	 */
	@NonNull
	T read(@NonNull JsonNode node);
	
	/**
	 * Checks a value against the constraints of the type.<br>
	 *
	 * @throws IllegalArgumentException If the value does not fit the type
	 */
	@NonNull
	default T validate(@NonNull T value) {
		return value;
	}
	
	record Flag() implements SettingType<Boolean> {
		
		@Override
		public @NonNull String id() {
			return "boolean";
		}
		
		@Override
		public @NonNull Boolean parse(@NonNull String stored) {
			return switch (stored) {
				case "true" -> true;
				case "false" -> false;
				default -> throw new IllegalArgumentException("not a boolean");
			};
		}
		
		@Override
		public @NonNull Boolean read(@NonNull JsonNode node) {
			if (!node.isBoolean()) {
				throw new IllegalArgumentException("must be true or false");
			}
			return node.booleanValue();
		}
	}
	
	/**
	 * A whole number within a range.<br>
	 *
	 * @param unit The unit of the number shown by the ui, e.g. {@code bytes} or {@code minutes}, empty for a plain number
	 */
	record Number(long min, long max, @NonNull String unit) implements SettingType<Long> {
		
		public Number {
			Objects.requireNonNull(unit, "Unit must not be null");
			if (min > max) {
				throw new IllegalArgumentException("Minimum must not be greater than the maximum");
			}
		}
		
		@Override
		public @NonNull String id() {
			return "number";
		}
		
		@Override
		public @NonNull Long parse(@NonNull String stored) {
			try {
				return this.validate(Long.parseLong(stored));
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("not a number");
			}
		}
		
		@Override
		public @NonNull Long read(@NonNull JsonNode node) {
			if (!node.isIntegralNumber() || !node.canConvertToLong()) {
				throw new IllegalArgumentException("must be a whole number");
			}
			return this.validate(node.longValue());
		}
		
		@Override
		public @NonNull Long validate(@NonNull Long value) {
			if (value < this.min || value > this.max) {
				throw new IllegalArgumentException("must be between " + this.min + " and " + this.max);
			}
			return value;
		}
	}
	
	/**
	 * One of a fixed list of values.<br>
	 */
	record Choice(@NonNull List<String> choices) implements SettingType<String> {
		
		public Choice {
			choices = List.copyOf(choices);
			if (choices.isEmpty()) {
				throw new IllegalArgumentException("A choice needs at least one value");
			}
		}
		
		@Override
		public @NonNull String id() {
			return "choice";
		}
		
		@Override
		public @NonNull String parse(@NonNull String stored) {
			return this.validate(stored);
		}
		
		@Override
		public @NonNull String read(@NonNull JsonNode node) {
			if (!node.isString()) {
				throw new IllegalArgumentException("must be one of " + this.choices);
			}
			return this.validate(node.stringValue());
		}
		
		@Override
		public @NonNull String validate(@NonNull String value) {
			if (!this.choices.contains(value)) {
				throw new IllegalArgumentException("must be one of " + this.choices);
			}
			return value;
		}
	}
	
	/**
	 * A free text of limited length, surrounding whitespace is removed.<br>
	 *
	 * @param check Validates the text further and returns it, e.g. a list of patterns, throws an {@link IllegalArgumentException} whose message
	 * completes the sentence {@code "Invalid value of key, it ..."}
	 */
	record Text(int maxLength, @NonNull UnaryOperator<String> check) implements SettingType<String> {
		
		public Text {
			Objects.requireNonNull(check, "Check must not be null");
			if (maxLength < 1) {
				throw new IllegalArgumentException("Maximum length must be at least 1");
			}
		}
		
		public Text(int maxLength) {
			this(maxLength, UnaryOperator.identity());
		}
		
		@Override
		public @NonNull String id() {
			return "text";
		}
		
		@Override
		public @NonNull String parse(@NonNull String stored) {
			return this.validate(stored);
		}
		
		@Override
		public @NonNull String read(@NonNull JsonNode node) {
			if (!node.isString()) {
				throw new IllegalArgumentException("must be a text");
			}
			return this.validate(node.stringValue().strip());
		}
		
		@Override
		public @NonNull String validate(@NonNull String value) {
			if (value.length() > this.maxLength) {
				throw new IllegalArgumentException("must have at most " + this.maxLength + " characters");
			}
			return this.check.apply(value);
		}
	}
}
