package net.luis.artifactory.repository;

import com.sun.net.httpserver.HttpServer;
import net.luis.artifactory.database.entity.RemoteConfigEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class UpstreamPolicyTest {
	
	private final UpstreamPolicy.Lookup original = UpstreamPolicy.lookup;
	
	@AfterEach
	void restoreLookup() {
		UpstreamPolicy.lookup = this.original;
	}
	
	/**
	 * Simulates a DNS server with the given answers per host, the last answer of a host is repeated.<br>
	 */
	private static void dns(Map<String, List<String>> answers) {
		Map<String, AtomicInteger> calls = new HashMap<>();
		UpstreamPolicy.lookup = host -> {
			List<String> answer = answers.get(host);
			if (answer == null) {
				throw new UnknownHostException(host);
			}
			int call = calls.computeIfAbsent(host, _ -> new AtomicInteger()).getAndIncrement();
			try {
				return addresses(answer.get(Math.min(call, answer.size() - 1)));
			} catch (Exception e) {
				throw new UnknownHostException(e.getMessage());
			}
		};
	}
	
	private static InetAddress[] addresses(String... literals) throws Exception {
		InetAddress[] result = new InetAddress[literals.length];
		for (int i = 0; i < literals.length; i++) {
			result[i] = InetAddress.getByName(literals[i]);
		}
		return result;
	}
	
	@Test
	void internalAddresses() throws Exception {
		for (String address : new String[] { "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1" }) {
			assertTrue(UpstreamPolicy.isInternal(InetAddress.getByName(address)), address);
		}
		for (String address : new String[] { "8.8.8.8", "151.101.0.223", "100.128.0.1", "2a04:4e42::223" }) {
			assertFalse(UpstreamPolicy.isInternal(InetAddress.getByName(address)), address);
		}
	}
	
	@Test
	void publicUpstreamCanNotLinkInternalHosts() throws Exception {
		InetAddress[] upstream = addresses("151.101.0.223");
		assertTrue(UpstreamPolicy.allows(upstream, addresses("151.101.64.223")), "a public file host");
		assertFalse(UpstreamPolicy.allows(upstream, addresses("169.254.169.254")), "the cloud metadata service");
		assertFalse(UpstreamPolicy.allows(upstream, addresses("10.0.0.5")), "a private address");
		assertFalse(UpstreamPolicy.allows(upstream, addresses("8.8.8.8", "127.0.0.1")), "a host with one internal address");
		assertFalse(UpstreamPolicy.allows(new InetAddress[0], addresses("127.0.0.1")), "an unresolvable upstream");
	}
	
	@Test
	void internalUpstreamMayLinkInternalHosts() throws Exception {
		assertTrue(UpstreamPolicy.allows(addresses("10.0.0.2"), addresses("10.0.0.5")));
		assertTrue(UpstreamPolicy.allows(addresses("127.0.0.1"), addresses("8.8.8.8")));
	}
	
	@Test
	void upstreamHostAndSchemes() {
		assertTrue(UpstreamPolicy.allows(URI.create("http://169.254.169.254/repo"), URI.create("http://169.254.169.254/other")), "the configured upstream itself");
		assertFalse(UpstreamPolicy.allows(URI.create("https://pypi.org/simple"), URI.create("file:///etc/passwd")));
		assertFalse(UpstreamPolicy.allows(URI.create("https://pypi.org/simple"), URI.create("ftp://pypi.org/file")));
	}
	
	@Test
	void sameOrigin() {
		assertTrue(UpstreamPolicy.sameOrigin(URI.create("https://Repo.example.com/maven"), URI.create("https://repo.example.com:443/other")));
		assertFalse(UpstreamPolicy.sameOrigin(URI.create("https://repo.example.com/maven"), URI.create("http://repo.example.com/maven")));
		assertFalse(UpstreamPolicy.sameOrigin(URI.create("https://repo.example.com/maven"), URI.create("https://files.example.com/maven")));
		assertFalse(UpstreamPolicy.sameOrigin(URI.create("http://localhost:8080/a"), URI.create("http://localhost:8081/a")));
	}
	
	@Test
	void aHostResolvingToAnInternalAddressIsRefused() {
		dns(Map.of("metadata.test", List.of("169.254.169.254")));
		assertFalse(UpstreamPolicy.allows(URI.create("https://151.101.0.223/simple"), URI.create("http://metadata.test/latest/meta-data")));
	}
	
	@Test
	void theConnectionUsesTheCheckedAddressesOfAHost() throws Exception {
		// DNS rebinding: the first answer is public, every later one points to the cloud metadata service
		dns(Map.of("rebind.test", List.of("151.101.64.223", "169.254.169.254")));
		assertTrue(UpstreamPolicy.allows(URI.create("https://151.101.0.223/simple"), URI.create("https://rebind.test/file.whl")));
		// The http client resolves the host again for the connection, the resolver of the JVM answers with the checked address
		assertArrayEquals(addresses("151.101.64.223"), InetAddress.getAllByName("rebind.test"));
		assertFalse(UpstreamPolicy.allows(URI.create("https://151.101.0.223/simple"), URI.create("https://rebind.test/file.whl")), "the next check sees the new answer");
		assertArrayEquals(addresses("169.254.169.254"), UpstreamPolicy.pinned("rebind.test"));
	}
	
	@Test
	void aRedirectOfAPublicUpstreamToAnInternalHostIsNotFollowed() throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		List<String> requested = Collections.synchronizedList(new ArrayList<>());
		int port = server.getAddress().getPort();
		server.createContext("/", exchange -> {
			requested.add(exchange.getRequestURI().getPath());
			exchange.getResponseHeaders().add("Location", "http://internal.test:" + port + "/secret");
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
		server.start();
		try {
			// The upstream looks public to the policy, its connection reaches the local server through the pinned address
			dns(Map.of("upstream.test", List.of("151.101.0.223"), "internal.test", List.of("127.0.0.1")));
			UpstreamPolicy.pin("upstream.test", addresses("127.0.0.1"));
			RemoteConfigEntity remote = new RemoteConfigEntity("remote", "http://upstream.test:" + port + "/repo", true, null, null, null);
			assertNull(new ProxyService(1024).send(remote, "GET", URI.create("http://upstream.test:" + port + "/repo/file.tar.gz"), Map.of(), null));
			assertEquals(List.of("/repo/file.tar.gz"), requested, "the redirect to the internal host is not requested");
		} finally {
			server.stop(0);
		}
	}
}
