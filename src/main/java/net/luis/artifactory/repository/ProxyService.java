package net.luis.artifactory.repository;

import net.luis.artifactory.database.entity.RemoteConfigEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.UnaryOperator;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPInputStream;

/**
 * Fetches artifacts from the upstream of a remote (proxy) repository.<br>
 */
public class ProxyService {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(ProxyService.class);
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
	/**
	 * The request timeout of the client ends once the headers arrived, a body that stalls for longer than this fails the read instead of
	 * blocking the request thread without limit.<br>
	 */
	private static final Duration BODY_IDLE_TIMEOUT = Duration.ofSeconds(60);
	private static final int MAX_REDIRECTS = 5;
	private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
	/**
	 * Every read of an upstream body schedules a task that is cancelled once the read returned, a cancelled task is removed right away,
	 * the queue would otherwise keep the tasks of every read of the last minute.<br>
	 */
	private static final ScheduledThreadPoolExecutor WATCHDOG = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().name("upstream-watchdog").daemon().factory());
	
	static {
		WATCHDOG.setRemoveOnCancelPolicy(true);
	}
	
	private final HttpClient httpClient;
	private final long maxBytes;
	private final UnaryOperator<String> names;
	
	public ProxyService(long maxBytes) {
		this(maxBytes, null, UnaryOperator.identity());
	}
	
	/**
	 * @param upstreamProxy The http proxy of the upstream requests, null to connect directly.
	 * The proxy of the JVM ({@code https.proxyHost}) is never used: a proxy resolves the host itself, so the {@link UpstreamPolicy} could not pin the checked addresses
	 * and a configured proxy has to refuse internal addresses on its own
	 * @param names Returns the readable form of a repository id for the log
	 */
	public ProxyService(long maxBytes, @Nullable InetSocketAddress upstreamProxy, @NonNull UnaryOperator<String> names) {
		this.names = Objects.requireNonNull(names, "Names must not be null");
		this.maxBytes = maxBytes;
		// Redirects are followed by hand, so every hop is checked against the upstream policy and the credentials stay with the upstream
		this.httpClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.proxy(upstreamProxy == null ? HttpClient.Builder.NO_PROXY : ProxySelector.of(upstreamProxy))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
	}
	
	@NonNull
	private static String encodePath(@NonNull String path) {
		StringBuilder encoded = new StringBuilder();
		for (String segment : path.split("/")) {
			if (segment.isEmpty()) {
				continue;
			}
			if (encoded.length() > 0) {
				encoded.append('/');
			}
			encoded.append(encodeSegment(segment));
		}
		return encoded.toString();
	}
	
	/**
	 * Percent-encodes one path segment of an upstream url.<br>
	 */
	@NonNull
	public static String encodeSegment(@NonNull String segment) {
		return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
	}
	
	/**
	 * Returns the url of a path below the upstream url of a remote repository.<br>
	 *
	 * @return The url, null if the upstream url is invalid
	 */
	@Nullable
	public static URI resolve(@NonNull RemoteConfigEntity remote, @NonNull String path) {
		try {
			return URI.create(remote.url() + "/" + encodePath(path));
		} catch (IllegalArgumentException e) {
			LOGGER.warn("Invalid upstream url for repository {}: {}", remote.repository(), remote.url(), e);
			return null;
		}
	}
	
	/**
	 * Opens a path at the upstream, the body is streamed and has to be closed by the caller.<br>
	 * A response larger than the max size is rejected by its {@code Content-Length} before the download, a body without (or with a wrong) length
	 * fails with an {@link IOException} once it exceeds the max size, so a request never buffers more than a read buffer.<br>
	 *
	 * @return The response, null if the path is not found upstream, it is too large or the request fails
	 */
	@Nullable
	public Response open(@NonNull RemoteConfigEntity remote, @NonNull String path) {
		URI uri = resolve(remote, path);
		return uri == null ? null : this.open(remote, uri, Map.of());
	}
	
	/**
	 * Opens an url for a remote repository, its upstream or a url its metadata links, the body is streamed and has to be closed by the caller.<br>
	 * <p>
	 *     Only http and https urls that the {@link UpstreamPolicy} allows are requested, and every redirect is checked the same way.
	 *     The upstream credentials are only sent to the origin of the upstream url, a link or redirect to another host gets no credentials,
	 *     because the other host must not learn the credentials of the upstream. A redirect from https to http is not followed.
	 *     A body encoded with gzip, as some NuGet feeds always send it, is decoded and the max size applies to the decoded body.
	 * </p>
	 *
	 * @param headers Additional request headers, e.g. {@code Accept} or the {@code If-None-Match} of a revalidation
	 * @return The response with the status 200, or 304 for a revalidation, null if the url is not found, not allowed, too large or the request fails
	 */
	@Nullable
	public Response open(@NonNull RemoteConfigEntity remote, @NonNull URI uri, @NonNull Map<String, String> headers) {
		Response response = this.send(remote, "GET", uri, headers, null);
		if (response != null && response.status() != 200 && response.status() != 304) {
			response.closeQuietly();
			return null;
		}
		return response;
	}
	
	/**
	 * Sends a request for a remote repository and returns the final response of any status, redirects are followed as for {@link #open(RemoteConfigEntity, URI, Map)}.<br>
	 * A response with a status other than 200, 206 and 304 has an empty body, its headers (e.g. the {@code WWW-Authenticate} of a 401) are kept.<br>
	 *
	 * @param method The request method, {@code GET} or {@code HEAD}
	 * @param authorization The {@code Authorization} header for the origin of the url, e.g. the bearer token of a registry or the credentials for its token realm,
	 * it is not sent to a redirect to another origin. Null sends the upstream credentials to the origin of the upstream url instead
	 * @return The response, null if the url is not allowed, too large or the request fails
	 */
	@Nullable
	public Response send(@NonNull RemoteConfigEntity remote, @NonNull String method, @NonNull URI uri, @NonNull Map<String, String> headers, @Nullable String authorization) {
		URI upstream;
		try {
			upstream = URI.create(remote.url());
		} catch (IllegalArgumentException e) {
			LOGGER.warn("Invalid upstream url for repository {}: {}", remote.repository(), remote.url(), e);
			return null;
		}
		URI current = uri;
		try {
			for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
				if (!UpstreamPolicy.allows(upstream, current)) {
					LOGGER.warn("Not requesting {} for repository {}, the host is not allowed for the upstream {}", current, this.names.apply(remote.repository()), remote.url());
					return null;
				}
				HttpResponse<InputStream> response = this.httpClient.send(this.request(remote, upstream, uri, current, method, headers, authorization), HttpResponse.BodyHandlers.ofInputStream());
				int status = response.statusCode();
				if (REDIRECTS.contains(status)) {
					response.body().close();
					String location = response.headers().firstValue("Location").orElse(null);
					if (location == null) {
						return null;
					}
					URI next = current.resolve(location.strip());
					if ("https".equalsIgnoreCase(current.getScheme()) && !"https".equalsIgnoreCase(next.getScheme())) {
						LOGGER.warn("Not following the redirect of {} to {}, it leaves https", current, next);
						return null;
					}
					current = next;
					continue;
				}
				if (status != 200 && status != 206 && status != 304) {
					response.body().close();
					return new Response(status, InputStream.nullInputStream(), response.headers().firstValue("Content-Type").orElse(null), -1, null, null, current, response.headers());
				}
				return this.response(remote, current, response);
			}
			LOGGER.warn("Too many redirects for {} of repository {}", uri, this.names.apply(remote.repository()));
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} catch (Exception e) {
			LOGGER.warn("Failed to fetch {} from upstream of {} ({})", current, this.names.apply(remote.repository()), remote.url(), e);
			return null;
		}
	}
	
	@NonNull
	private HttpRequest request(@NonNull RemoteConfigEntity remote, @NonNull URI upstream, @NonNull URI origin, @NonNull URI uri, @NonNull String method, @NonNull Map<String, String> headers, @Nullable String authorization) {
		HttpRequest.Builder builder = HttpRequest.newBuilder()
			.uri(uri)
			.timeout(REQUEST_TIMEOUT)
			.header("User-Agent", "LArtifactory-Proxy")
			.method(method, HttpRequest.BodyPublishers.noBody());
		headers.forEach(builder::header);
		if (authorization != null) {
			if (UpstreamPolicy.sameOrigin(origin, uri)) {
				builder.header("Authorization", authorization);
			}
		} else if (remote.username() != null && !remote.username().isBlank() && UpstreamPolicy.sameOrigin(upstream, uri)) {
			builder.header("Authorization", basic(remote));
		}
		return builder.build();
	}
	
	/**
	 * The basic authorization of the upstream credentials of a remote repository.<br>
	 */
	@NonNull
	public static String basic(@NonNull RemoteConfigEntity remote) {
		String credentials = Objects.requireNonNullElse(remote.username(), "") + ":" + (remote.password() == null ? "" : remote.password());
		return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
	}
	
	@Nullable
	private Response response(@NonNull RemoteConfigEntity remote, @NonNull URI uri, @NonNull HttpResponse<InputStream> response) throws IOException {
		long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
		if (length > this.maxBytes) {
			response.body().close();
			LOGGER.warn("Upstream artifact {} from {} exceeds the max size ({} > {})", uri, this.names.apply(remote.repository()), length, this.maxBytes);
			return null;
		}
		String encoding = response.headers().firstValue("Content-Encoding").orElse("identity").strip().toLowerCase(Locale.ROOT);
		InputStream body = new IdleTimeoutInputStream(response.body(), BODY_IDLE_TIMEOUT);
		if ("gzip".equals(encoding) || "x-gzip".equals(encoding)) {
			// A revalidation and a HEAD request have no body to decode
			body = response.statusCode() == 304 || "HEAD".equals(response.request().method()) ? body : new GZIPInputStream(body);
			length = -1;
		} else if (!"identity".equals(encoding)) {
			body.close();
			LOGGER.warn("Upstream {} of {} answered with the unsupported content encoding {}", uri, this.names.apply(remote.repository()), encoding);
			return null;
		}
		String contentType = response.headers().firstValue("Content-Type").orElse(null);
		String etag = response.headers().firstValue("ETag").orElse(null);
		String lastModified = response.headers().firstValue("Last-Modified").orElse(null);
		return new Response(response.statusCode(), new LimitedInputStream(body, this.maxBytes, uri.toString()), contentType, length, etag, lastModified, uri, response.headers());
	}
	
	/**
	 * A streamed upstream response.<br>
	 *
	 * @param status 200, or 304 if a revalidation found the content unchanged (the body is then empty), another status only for {@link #send} (the body is then empty)
	 * @param contentLength The announced length of the body, -1 if unknown
	 * @param etag The entity tag of the content, used to revalidate it
	 * @param lastModified The {@code Last-Modified} header of the content, used to revalidate it
	 * @param uri The url that answered, after redirects, relative links of the content resolve against it
	 * @param headers All headers of the response
	 */
	public record Response(int status, @NonNull InputStream body, @Nullable String contentType, long contentLength, @Nullable String etag, @Nullable String lastModified, @NonNull URI uri,
						   @NonNull HttpHeaders headers) implements Closeable {
		
		/**
		 * Returns the first value of a header, null if the response has none.<br>
		 */
		@Nullable
		public String header(@NonNull String name) {
			return this.headers.firstValue(name).orElse(null);
		}
		
		@Override
		public void close() throws IOException {
			this.body.close();
		}
		
		public void closeQuietly() {
			try {
				this.body.close();
			} catch (IOException ignored) {}
		}
	}
	
	/**
	 * Fails the read once more than the limit was read.<br>
	 */
	private static final class LimitedInputStream extends FilterInputStream {
		
		private final long limit;
		private final String path;
		private long read;
		
		private LimitedInputStream(@NonNull InputStream input, long limit, @NonNull String path) {
			super(input);
			this.limit = limit;
			this.path = path;
		}
		
		private int count(int value) throws IOException {
			if (value > 0) {
				this.read += value;
				if (this.read > this.limit) {
					throw new IOException("Upstream artifact " + this.path + " exceeds the max size of " + this.limit + " bytes");
				}
			}
			return value;
		}
		
		@Override
		public int read() throws IOException {
			int value = super.read();
			if (value >= 0) {
				this.count(1);
			}
			return value;
		}
		
		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			return this.count(super.read(buffer, offset, length));
		}
	}
	
	/**
	 * Closes the stream if a single read blocks for longer than the timeout, the blocked read then fails with an {@link IOException}.<br>
	 */
	private static final class IdleTimeoutInputStream extends FilterInputStream {
		
		private final long timeoutMillis;
		private volatile boolean timedOut;
		
		private IdleTimeoutInputStream(@NonNull InputStream input, @NonNull Duration timeout) {
			super(input);
			this.timeoutMillis = timeout.toMillis();
		}
		
		private <T> T guarded(@NonNull Callable<T> read) throws IOException {
			ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
				this.timedOut = true;
				try {
					this.in.close();
				} catch (IOException ignored) {}
			}, this.timeoutMillis, TimeUnit.MILLISECONDS);
			try {
				return read.call();
			} catch (IOException e) {
				throw this.timedOut ? new IOException("Upstream stopped sending data for " + this.timeoutMillis / 1000 + " seconds", e) : e;
			} catch (Exception e) {
				throw new IOException(e);
			} finally {
				watchdog.cancel(false);
			}
		}
		
		@Override
		public int read() throws IOException {
			return this.guarded(this.in::read);
		}
		
		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			return this.guarded(() -> this.in.read(buffer, offset, length));
		}
	}
}
