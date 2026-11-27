package net.luis.artifactory.http;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Map;

public class HttpError extends RuntimeException {
	
	private final int status;
	private final Map<String, String> headers;
	@Nullable private final String contentType;
	@Nullable private final String body;
	
	private HttpError(int status, @NonNull String message, @Nullable String contentType, @Nullable String body, @NonNull Map<String, String> headers) {
		super(message);
		this.status = status;
		this.contentType = contentType;
		this.body = body;
		this.headers = Map.copyOf(headers);
	}
	
	@NonNull
	public static HttpError of(int status, @NonNull String message) {
		return new HttpError(status, message, "text/plain", message, Map.of());
	}
	
	@NonNull
	public static HttpError json(int status, @NonNull String message, @NonNull String json) {
		return new HttpError(status, message, "application/json", json, Map.of());
	}
	
	@NonNull
	public static HttpError json(int status, @NonNull String message, @NonNull String json, @NonNull Map<String, String> headers) {
		return new HttpError(status, message, "application/json", json, headers);
	}
	
	@NonNull
	public static HttpError empty(int status) {
		return new HttpError(status, "HTTP " + status, null, null, Map.of());
	}
	
	@NonNull
	public static HttpError badRequest(@NonNull String message) {
		return of(400, message);
	}
	
	@NonNull
	public static HttpError notFound() {
		return of(404, "No such package or version");
	}
	
	@NonNull
	public static HttpError notFound(@NonNull String message) {
		return of(404, message);
	}
	
	@NonNull
	public static HttpError conflict(@NonNull String message) {
		return of(409, message);
	}
	
	@NonNull
	public static HttpError forbidden(@NonNull String message) {
		return of(403, message);
	}
	
	@NonNull
	public static HttpError unauthorized(@NonNull String challenge) {
		return new HttpError(401, "Unauthorized", "text/plain", "Authentication required", Map.of("WWW-Authenticate", challenge));
	}
	
	/**
	 * The password of a user with two-factor authentication was used directly, only tokens and web ui sessions are accepted.<br>
	 */
	@NonNull
	public static HttpError mfaRequired() {
		String message = "Two-factor authentication is enabled for this user, sign in to the web ui or use an access token";
		return new HttpError(401, message, "text/plain", message, Map.of("WWW-Authenticate", "Basic realm=\"artifactory\""));
	}
	
	@NonNull
	public static HttpError payloadTooLarge() {
		return of(413, "Artifact exceeds configured max upload size");
	}
	
	/**
	 * The upload would make the files of the repository exceed its storage quota.<br>
	 * 507 instead of 413, the request itself is acceptable and the same file fits once space was freed or the quota was raised.<br>
	 */
	@NonNull
	public static HttpError insufficientStorage(long maxSize, long usedSize) {
		return of(507, "Storage quota of the repository exceeded (" + usedSize + " of " + maxSize + " bytes used)");
	}
	
	@NonNull
	public static HttpError tooManyRequests(long retryAfterSeconds) {
		return new HttpError(429, "Too many failed logins", "text/plain", "Too many failed logins, try again later", Map.of("Retry-After", String.valueOf(retryAfterSeconds)));
	}
	
	@NonNull
	public static HttpError methodNotAllowed() {
		return of(405, "Method not allowed");
	}
	
	@NonNull
	public static HttpError rateLimited(long retryAfterSeconds) {
		return new HttpError(429, "Rate limit exceeded", "text/plain", "Rate limit exceeded", Map.of("Retry-After", String.valueOf(Math.max(1, retryAfterSeconds))));
	}
	
	public int status() {
		return this.status;
	}
	
	@NonNull
	public Map<String, String> headers() {
		return this.headers;
	}
	
	@Nullable
	public String contentType() {
		return this.contentType;
	}
	
	@Nullable
	public String body() {
		return this.body;
	}
}
