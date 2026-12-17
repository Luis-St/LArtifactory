package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.*;
import java.net.spi.InetAddressResolver;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides which urls a remote repository may request besides its upstream and where the upstream credentials may be sent.<br>
 * <p>
 *     The metadata of an upstream links artifacts on other hosts (PyPI files on {@code files.pythonhosted.org}, crates on {@code static.crates.io}),
 *     so a remote repository follows links and redirects to other hosts. A public upstream must not be able to make the server request an internal address
 *     (server side request forgery), so a host other than the upstream host may only resolve to an internal address if the upstream host does as well.
 *     An upstream inside the network is trusted to link other internal hosts, a public one is not.
 *     The addresses of a host that passed the check for a public upstream are pinned for a minute, the {@link PinningResolverProvider} resolves the host
 *     of the connection to them, so a host can not answer the check with a public address and the connection with an internal one.
 *     Only such addresses are pinned, every pin therefore holds public addresses only: a refused check pins nothing,
 *     and the check of an internal upstream pins nothing because it allows every target, so no pin can hand an internal address to another request.
 * </p>
 */
public final class UpstreamPolicy {

	/**
	 * How long the checked addresses of a host are used for its connections, longer than a request takes to connect after its check.<br>
	 */
	private static final Duration PIN_DURATION = Duration.ofMinutes(1);
	private static final Map<String, Pin> PINS = new ConcurrentHashMap<>();
	/**
	 * Resolves a host for the check, the resolver of the JVM without the pins, replaceable by tests that simulate a DNS server.<br>
	 */
	static volatile Lookup lookup = UpstreamPolicy::lookup;

	private UpstreamPolicy() {}

	/**
	 * The addresses a host was checked with, null if it was not checked within {@link #PIN_DURATION}.<br>
	 */
	static InetAddress @Nullable [] pinned(@NonNull String host) {
		Pin pin = PINS.get(host.toLowerCase(Locale.ROOT));
		return pin == null || pin.until().isBefore(Instant.now()) ? null : pin.addresses().clone();
	}

	/**
	 * Pins the checked addresses of a host for its connections.<br>
	 * Only called with the public addresses of a passed check, tests also pin a host to reach a local server.<br>
	 */
	static void pin(@NonNull String host, InetAddress @NonNull [] addresses) {
		Instant now = Instant.now();
		PINS.values().removeIf(pin -> pin.until().isBefore(now));
		PINS.put(host.toLowerCase(Locale.ROOT), new Pin(addresses.clone(), now.plus(PIN_DURATION)));
	}

	private static InetAddress @NonNull [] lookup(@NonNull String host) throws UnknownHostException {
		InetAddressResolver builtin = PinningResolverProvider.builtin();
		if (builtin == null) {
			return InetAddress.getAllByName(host);
		}
		return builtin.lookupByName(host, InetAddressResolver.LookupPolicy.of(InetAddressResolver.LookupPolicy.IPV4 | InetAddressResolver.LookupPolicy.IPV6)).toArray(InetAddress[]::new);
	}

	/**
	 * Whether the url is an http or https url.<br>
	 */
	public static boolean isHttp(@NonNull URI uri) {
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		return ("http".equals(scheme) || "https".equals(scheme)) && uri.getHost() != null;
	}

	/**
	 * Whether both urls have the same scheme, host and port, the upstream credentials are only sent to the origin of the upstream.<br>
	 */
	public static boolean sameOrigin(@NonNull URI first, @NonNull URI second) {
		if (!isHttp(first) || !isHttp(second)) {
			return false;
		}
		return first.getScheme().equalsIgnoreCase(second.getScheme()) && first.getHost().equalsIgnoreCase(second.getHost()) && port(first) == port(second);
	}

	private static int port(@NonNull URI uri) {
		if (uri.getPort() >= 0) {
			return uri.getPort();
		}
		return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}

	/**
	 * Whether a remote repository with the upstream may request the target, a link of its metadata or a redirect of the upstream.<br>
	 * The upstream host itself is always allowed, it was configured by an administrator.<br>
	 */
	public static boolean allows(@NonNull URI upstream, @NonNull URI target) {
		if (!isHttp(target)) {
			return false;
		}
		if (isHttp(upstream) && upstream.getHost().equalsIgnoreCase(target.getHost())) {
			return true;
		}
		String host = unbracket(target.getHost());
		InetAddress[] targetAddresses = resolve(host);
		if (targetAddresses == null) {
			return false;
		}
		InetAddress[] upstreamAddresses = isHttp(upstream) ? resolve(unbracket(upstream.getHost())) : null;
		upstreamAddresses = upstreamAddresses == null ? new InetAddress[0] : upstreamAddresses;
		if (!allows(upstreamAddresses, targetAddresses)) {
			// A refused check pins nothing, its addresses must never reach a connection
			return false;
		}
		// An internal upstream may request every target, the connection then does not depend on the answer of the check.
		// The target of a public upstream passed with public addresses only, the connection has to use exactly these.
		if (!anyInternal(upstreamAddresses) && !isLiteral(host)) {
			pin(host, targetAddresses);
		}
		return true;
	}
	
	/**
	 * Whether a target with the addresses may be requested for an upstream with the addresses.<br>
	 *
	 * @param upstream The addresses of the upstream host, empty if it can not be resolved
	 * @param target The addresses of the target host
	 */
	static boolean allows(@NonNull InetAddress[] upstream, @NonNull InetAddress[] target) {
		if (!anyInternal(target)) {
			return target.length > 0;
		}
		return anyInternal(upstream);
	}
	
	private static boolean anyInternal(@NonNull InetAddress[] addresses) {
		for (InetAddress address : addresses) {
			if (isInternal(address)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether the address is not reachable from the internet: loopback, link local (including cloud metadata services), private,
	 * unique local (IPv6), carrier grade NAT, multicast, the wildcard address and the reserved ranges.<br>
	 * An IPv6 address that embeds an IPv4 address (NAT64, 6to4, IPv4-mapped and IPv4-compatible) is internal if the embedded address is,
	 * a NAT64 gateway or a 6to4 relay would otherwise forward a request for {@code 64:ff9b::a9fe:a9fe} to {@code 169.254.169.254}.<br>
	 */
	static boolean isInternal(@NonNull InetAddress address) {
		if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
			return true;
		}
		byte[] bytes = address.getAddress();
		if (address instanceof Inet6Address) {
			// Unique local addresses fc00::/7, the IPv6 counterpart of the private IPv4 ranges
			if ((bytes[0] & 0xFE) == 0xFC) {
				return true;
			}
			// The local use NAT64 prefix 64:ff9b:1::/48 translates to addresses of the operator, which are internal by definition
			if (prefix(bytes, 0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01)) {
				return true;
			}
			byte[] embedded = embeddedIpv4(bytes);
			if (embedded != null) {
				try {
					return isInternal(InetAddress.getByAddress(embedded));
				} catch (UnknownHostException e) {
					return true;
				}
			}
			return false;
		}
		int first = bytes[0] & 0xFF;
		int second = bytes[1] & 0xFF;
		// Carrier grade NAT 100.64.0.0/10, the "this network" range 0.0.0.0/8, the protocol assignments 192.0.0.0/24,
		// the benchmark range 198.18.0.0/15 and the reserved range 240.0.0.0/4 including the broadcast address
		return (first == 100 && (second & 0xC0) == 64) || first == 0 || (first == 192 && second == 0 && bytes[2] == 0) || (first == 198 && (second & 0xFE) == 18) || first >= 240;
	}
	
	/**
	 * Returns the IPv4 address an IPv6 address embeds, null if it embeds none.<br>
	 */
	private static byte @Nullable [] embeddedIpv4(byte @NonNull [] bytes) {
		// NAT64 64:ff9b::/96, the IPv4 address is the last 32 bits
		if (prefix(bytes, 0x00, 0x64, 0xFF, 0x9B, 0, 0, 0, 0, 0, 0, 0, 0)) {
			return Arrays.copyOfRange(bytes, 12, 16);
		}
		// 6to4 2002::/16, the IPv4 address follows the prefix
		if (prefix(bytes, 0x20, 0x02)) {
			return Arrays.copyOfRange(bytes, 2, 6);
		}
		// IPv4-mapped ::ffff:0:0/96 and the deprecated IPv4-compatible ::/96, the IPv4 address is the last 32 bits
		if (prefix(bytes, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF) || prefix(bytes, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)) {
			return Arrays.copyOfRange(bytes, 12, 16);
		}
		return null;
	}
	
	private static boolean prefix(byte @NonNull [] bytes, int @NonNull ... prefix) {
		for (int i = 0; i < prefix.length; i++) {
			if ((bytes[i] & 0xFF) != prefix[i]) {
				return false;
			}
		}
		return true;
	}

	@NonNull
	private static String unbracket(@NonNull String host) {
		return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
	}
	
	private static boolean isLiteral(@NonNull String host) {
		return host.indexOf(':') >= 0 || host.chars().allMatch(c -> c == '.' || Character.isDigit(c));
	}
	
	/**
	 * Resolves a host for the check without the pins and without the address cache of the JVM, an address literal is not resolved.<br>
	 * Nothing is pinned here, {@link #allows(URI, URI)} pins the addresses once the check passed.<br>
	 */
	private static InetAddress @Nullable [] resolve(@NonNull String host) {
		try {
			if (isLiteral(host)) {
				return new InetAddress[] { InetAddress.getByName(host) };
			}
			return lookup.resolve(host);
		} catch (UnknownHostException e) {
			return null;
		}
	}
	
	/**
	 * Resolves a host name to its addresses.<br>
	 */
	@FunctionalInterface
	interface Lookup {

		InetAddress @NonNull [] resolve(@NonNull String host) throws UnknownHostException;
	}

	private record Pin(InetAddress @NonNull [] addresses, @NonNull Instant until) {}
}
