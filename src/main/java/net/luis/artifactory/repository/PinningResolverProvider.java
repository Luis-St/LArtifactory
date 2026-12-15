package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.*;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.security.Security;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Resolves the hosts the {@link UpstreamPolicy} checked to the addresses it checked, every other host with the resolver of the JVM.<br>
 * <p>
 *     The policy resolves a host before the request and the http client resolves it again for the connection.
 *     A host whose DNS answers with a public address for the check and with an internal one for the connection (DNS rebinding)
 *     would pass the check otherwise, so the connection uses the addresses of the check while they are {@linkplain UpstreamPolicy#pin pinned}.
 *     The provider is installed for the whole JVM with {@code META-INF/services}, it is the only hook that the http client of the JDK offers.
 *     A pinned host is never passed to the resolver of the JVM, if no pinned address matches the lookup it is answered as unknown.
 * </p>
 * <p>
 *     The JVM caches the answers of its resolver in front of this provider, by default for 30 seconds,
 *     a connection would then use a cached answer instead of the pin of its check, for example an internal address of an earlier lookup of the host.
 *     The provider therefore disables the positive cache of the JVM, see {@link #disableAddressCache()}.
 * </p>
 */
public final class PinningResolverProvider extends InetAddressResolverProvider {

	static {
		disableAddressCache();
	}

	private static volatile @Nullable InetAddressResolver builtin;

	/**
	 * Disables the address cache of the JVM, every lookup reaches this provider and therefore the current pin of its host.<br>
	 * The cache policy is read once by the JVM, at its first cached lookup, so this has to run before:
	 * it runs when the provider is loaded, which the JVM does before its first lookup, and at the start of the application.<br>
	 */
	public static void disableAddressCache() {
		Security.setProperty("networkaddress.cache.ttl", "0");
	}

	/**
	 * The resolver of the JVM without the pinned addresses, null if this provider is not installed.<br>
	 */
	@Nullable
	static InetAddressResolver builtin() {
		return builtin;
	}

	@Override
	public InetAddressResolver get(@NonNull Configuration configuration) {
		InetAddressResolver resolver = configuration.builtinResolver();
		builtin = resolver;
		return pinning(resolver);
	}

	/**
	 * A resolver that answers a pinned host with its pinned addresses only and every other host with the given resolver.<br>
	 */
	@NonNull
	static InetAddressResolver pinning(@NonNull InetAddressResolver resolver) {
		return new InetAddressResolver() {
			@Override
			public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
				InetAddress[] pinned = UpstreamPolicy.pinned(host);
				if (pinned == null) {
					return resolver.lookupByName(host, policy);
				}
				int characteristics = policy.characteristics();
				InetAddress[] matching = Arrays.stream(pinned).filter(address -> address instanceof Inet4Address ? (characteristics & LookupPolicy.IPV4) != 0
					: (characteristics & LookupPolicy.IPV6) != 0).toArray(InetAddress[]::new);
				if (matching.length == 0) {
					// Asking the DNS again would bypass the check, the host may answer the connection with an internal address
					throw new UnknownHostException(host + " has no checked address for the lookup");
				}
				return Arrays.stream(matching);
			}

			@Override
			public String lookupByAddress(byte[] address) throws UnknownHostException {
				return resolver.lookupByAddress(address);
			}
		};
	}

	@Override
	public String name() {
		return "upstream-pinning";
	}
}
