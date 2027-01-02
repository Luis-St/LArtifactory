package net.luis.artifactory.handler.format;

import net.luis.artifactory.Services;
import net.luis.artifactory.database.entity.RemoteConfigEntity;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.repository.UpstreamPolicy;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Requests the distribution api of the upstream registry of a remote OCI repository.<br>
 * <p>
 *     Registries answer an anonymous request with a {@code Bearer} challenge that names a token realm, a service and a scope.
 *     The token is fetched from the realm, anonymously or with the upstream credentials, and kept until it expires,
 *     so a pull of an image with many layers fetches one token instead of one per request.
 *     The realm is usually another host than the registry ({@code auth.docker.io} for {@code registry-1.docker.io}),
 *     the upstream credentials are sent to it because the registry names it as the place to authenticate,
 *     but only if the {@link UpstreamPolicy} allows the host and only over https if the upstream is an https url.
 *     A registry that answers with a {@code Basic} challenge gets the upstream credentials directly.
 * </p>
 */
final class OciUpstream {

	private static final Logger LOGGER = LoggerFactory.getLogger(OciUpstream.class);
	/**
	 * The hosts of Docker Hub, which serves its official images only below {@code library/}.<br>
	 */
	private static final Set<String> DOCKER_HUB_HOSTS = Set.of("registry-1.docker.io", "docker.io", "index.docker.io", "registry.hub.docker.com");
	/**
	 * The lifetime of a token without {@code expires_in}, the distribution spec defines 60 seconds as the default.<br>
	 */
	private static final long DEFAULT_TOKEN_SECONDS = 60;
	/**
	 * A token is dropped this much before it expires, so a request in flight never carries an expired token.<br>
	 */
	private static final long TOKEN_MARGIN_SECONDS = 10;
	private static final int MAX_TOKENS = 10_000;
	private static final int MAX_TOKEN_RESPONSE = 64 * 1024;
	private final Services services;
	private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();

	OciUpstream(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}

	/**
	 * Returns the name of an image at the upstream.<br>
	 * Docker Hub serves official images such as {@code nginx} only as {@code library/nginx}. The docker cli adds the prefix itself for Docker Hub,
	 * but a client pulling {@code {host}/{repository}/nginx} through this server does not know that the upstream is Docker Hub, so the prefix is added here.
	 * The image keeps its name in the repository, so the cached image and its patterns use the name the client pulls.<br>
	 */
	@NonNull
	static String upstreamName(@NonNull RemoteConfigEntity remote, @NonNull String image) {
		if (image.contains("/")) {
			return image;
		}
		try {
			String host = URI.create(remote.url()).getHost();
			return host != null && DOCKER_HUB_HOSTS.contains(host.toLowerCase(Locale.ROOT)) ? "library/" + image : image;
		} catch (IllegalArgumentException e) {
			return image;
		}
	}

	/**
	 * Parses a {@code WWW-Authenticate} challenge into its scheme (key {@code ""}, lower case) and its parameters (keys in lower case).<br>
	 * Parameter values may be quoted strings, which can contain commas, e.g. {@code scope="repository:a:pull,push"}.<br>
	 */
	@NonNull
	static Map<String, String> parseChallenge(@NonNull String header) {
		Map<String, String> result = new HashMap<>();
		String value = header.strip();
		int space = value.indexOf(' ');
		result.put("", (space < 0 ? value : value.substring(0, space)).toLowerCase(Locale.ROOT));
		if (space < 0) {
			return result;
		}
		String rest = value.substring(space + 1);
		int i = 0;
		while (i < rest.length()) {
			while (i < rest.length() && (rest.charAt(i) == ',' || rest.charAt(i) == ' ')) {
				i++;
			}
			int equals = rest.indexOf('=', i);
			if (equals < 0) {
				break;
			}
			String key = rest.substring(i, equals).strip().toLowerCase(Locale.ROOT);
			i = equals + 1;
			StringBuilder parameter = new StringBuilder();
			if (i < rest.length() && rest.charAt(i) == '"') {
				i++;
				while (i < rest.length() && rest.charAt(i) != '"') {
					if (rest.charAt(i) == '\\' && i + 1 < rest.length()) {
						i++;
					}
					parameter.append(rest.charAt(i++));
				}
				i++;
			} else {
				while (i < rest.length() && rest.charAt(i) != ',') {
					parameter.append(rest.charAt(i++));
				}
			}
			result.put(key, parameter.toString().strip());
		}
		return result;
	}

	/**
	 * Requests an endpoint of an image at the upstream, a {@code Bearer} challenge is answered with a token from its realm and the request is sent again.<br>
	 *
	 * @param method {@code GET} or {@code HEAD}
	 * @param image The image name in the repository, mapped with {@link #upstreamName}
	 * @param endpoint The endpoint below the image, e.g. {@code manifests/latest} or {@code tags/list}
	 * @param query The raw query, null for none
	 * @return The response of any status, the caller has to close it, null if the upstream does not answer
	 */
	ProxyService.@Nullable Response open(@NonNull RemoteConfigEntity remote, @NonNull String method, @NonNull String image, @NonNull String endpoint, @Nullable String query, @NonNull Map<String, String> headers) {
		String name = upstreamName(remote, image);
		URI uri;
		try {
			uri = URI.create(remote.url() + "/v2/" + name + "/" + endpoint + (query == null || query.isEmpty() ? "" : "?" + query));
		} catch (IllegalArgumentException e) {
			return null;
		}
		String key = this.tokenKey(remote, name);
		CachedToken cached = this.tokens.get(key);
		String authorization = cached != null && cached.expiresAt().isAfter(Instant.now()) ? "Bearer " + cached.token() : null;
		ProxyService.Response response = this.services.proxy().send(remote, method, uri, headers, authorization);
		if (response == null || response.status() != 401) {
			return response;
		}
		String challenge = response.header("WWW-Authenticate");
		Map<String, String> parameters = challenge == null ? Map.of() : parseChallenge(challenge);
		if (!"bearer".equals(parameters.get("")) || parameters.get("realm") == null) {
			return response;
		}
		this.tokens.remove(key);
		String token = this.fetchToken(remote, parameters, name, key);
		if (token == null) {
			return response;
		}
		response.closeQuietly();
		return this.services.proxy().send(remote, method, uri, headers, "Bearer " + token);
	}

	/**
	 * Fetches a token from the realm of a challenge, with the upstream credentials if the repository has any.<br>
	 *
	 * @return The token, null if the realm is not allowed or does not hand out a token
	 */
	@Nullable
	private String fetchToken(@NonNull RemoteConfigEntity remote, @NonNull Map<String, String> challenge, @NonNull String name, @NonNull String key) {
		URI upstream;
		URI realm;
		try {
			upstream = URI.create(remote.url());
			StringBuilder query = new StringBuilder();
			if (challenge.get("service") != null) {
				query.append("service=").append(URLEncoder.encode(challenge.get("service"), StandardCharsets.UTF_8));
			}
			// The scope of the challenge is used as given, a registry that sends none gets the pull scope of the image
			String scope = Objects.requireNonNullElse(challenge.get("scope"), "repository:" + name + ":pull");
			query.append(query.isEmpty() ? "" : "&").append("scope=").append(URLEncoder.encode(scope, StandardCharsets.UTF_8));
			String base = challenge.get("realm");
			realm = URI.create(base + (base.contains("?") ? "&" : "?") + query);
		} catch (IllegalArgumentException e) {
			LOGGER.warn("Invalid token realm {} of the upstream of {}", challenge.get("realm"), this.services.repositories().reference(remote.repository()));
			return null;
		}
		if (!UpstreamPolicy.isHttp(realm) || ("https".equalsIgnoreCase(upstream.getScheme()) && !"https".equalsIgnoreCase(realm.getScheme()))) {
			LOGGER.warn("Not requesting the token realm {} of the upstream of {}, it is no https url", realm, this.services.repositories().reference(remote.repository()));
			return null;
		}
		boolean credentials = remote.username() != null && !remote.username().isBlank();
		ProxyService.Response response = this.services.proxy().send(remote, "GET", realm, Map.of("Accept", "application/json"), credentials ? ProxyService.basic(remote) : null);
		if (response == null) {
			return null;
		}
		JsonNode root;
		try (response) {
			if (response.status() != 200) {
				LOGGER.warn("The token realm {} of the upstream of {} answered with {}", realm.getHost(), this.services.repositories().reference(remote.repository()), response.status());
				return null;
			}
			root = Json.parse(response.body().readNBytes(MAX_TOKEN_RESPONSE));
		} catch (IOException | JacksonException e) {
			LOGGER.warn("Failed to read the token of the upstream of {}: {}", this.services.repositories().reference(remote.repository()), e.getMessage());
			return null;
		}
		String token = Json.text(root, "token");
		if (token == null || token.isBlank()) {
			token = Json.text(root, "access_token");
		}
		if (token == null || token.isBlank()) {
			return null;
		}
		long lifetime = root.path("expires_in").asLong(DEFAULT_TOKEN_SECONDS);
		if (lifetime <= 0) {
			lifetime = DEFAULT_TOKEN_SECONDS;
		}
		long cachedSeconds = lifetime - Math.min(TOKEN_MARGIN_SECONDS, lifetime / 2);
		if (this.tokens.size() >= MAX_TOKENS) {
			Instant now = Instant.now();
			this.tokens.values().removeIf(cached -> !cached.expiresAt().isAfter(now));
			if (this.tokens.size() >= MAX_TOKENS) {
				this.tokens.clear();
			}
		}
		this.tokens.put(key, new CachedToken(token, Instant.now().plus(Duration.ofSeconds(cachedSeconds))));
		return token;
	}

	/**
	 * The key of the token of an image, it includes the upstream and the credentials, so a changed configuration never uses a token of the old one.<br>
	 */
	@NonNull
	private String tokenKey(@NonNull RemoteConfigEntity remote, @NonNull String name) {
		return BlobStore.sha256Hex(remote.repository() + "\0" + remote.url() + "\0" + Objects.requireNonNullElse(remote.username(), "") + "\0" + Objects.requireNonNullElse(remote.password(), "")) + "\0" + name;
	}

	/**
	 * A token of the upstream for one image.<br>
	 *
	 * @param expiresAt When the token is dropped, a little before it expires
	 */
	private record CachedToken(@NonNull String token, @NonNull Instant expiresAt) {}
}
